package net.sybyline.scarlet.util;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TTSService implements Closeable {

    static final Logger LOG = LoggerFactory.getLogger("Scarlet/TTSService");

    private final boolean isWindows;
    private final boolean isLinux;

    String selectedVoice = "en"; // Default voice

    public TTSService(File dir, Listener listener) throws IOException {
        this.running = true;
        this.dir = dir;
        this.listener = listener;
        this.installedVoices = new CopyOnWriteArrayList<>();

        this.isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        this.isLinux   = System.getProperty("os.name").toLowerCase().contains("nux");

        if (isWindows) {
            initPowerShellTTS();
        } else if (isLinux) {
            initEspeak();
        } else {
            LOG.error("Unsupported OS for TTSService");
        }
    }

    /*  ----------  OS-specific initialisation  ----------  */

    private void initPowerShellTTS() throws IOException {
        LOG.info("Initializing PowerShell-based TTSService (Windows)");

        String psname = Sys.searchPath("powershell", "pwsh").orElse("powershell");

        byte[] srcBytes = MiscUtils.readAllBytes(TTSService.class.getResourceAsStream("TTSService.ps1"));
        String sourceString = new String(srcBytes, StandardCharsets.UTF_8);
        String psb64 = Base64.getEncoder().encodeToString(sourceString.getBytes(StandardCharsets.UTF_16LE));

        proc = Runtime.getRuntime().exec(new String[]{
            psname,
            "-Version", "5.0",
            "-NoLogo",
            "-NoProfile",
            "-InputFormat", "Text",
            "-OutputFormat", "Text",
            "-WindowStyle", "Hidden",
            "-ExecutionPolicy", "Bypass",
            "-EncodedCommand", psb64
        }, null, dir);

        this.stdin  = new PrintStream(proc.getOutputStream());
        this.stdout = proc.getInputStream();
        this.stderr = proc.getErrorStream();

        this.thread = new Thread(this::thread);
        this.thread.setName("TTSService thread");
        this.thread.setDaemon(true);
        this.thread.start();

        this.stdin.println(dir.getAbsolutePath());
    }

    private void initEspeak() {
        LOG.info("Initializing pico2wave-based TTSService (Linux)");
        this.listener.tts_init(this);
    }

    /*  ----------  public API  ----------  */

    public interface Listener {
        void tts_init(TTSService tts);
        void tts_ready(String job, File file);
    }

    public boolean isRunning() { return this.running; }

    public boolean submit(String identifier, String line) {
        if (!identifierPattern.matcher(identifier).matches()) {
            LOG.error("Illegal TTSService job identifier: '{}'", identifier);
            return false;
        }
        instructPendingVoice();
        String normalizedText = Normalizer.normalize(line, Normalizer.Form.NFKC);
        return submitBackend(identifier, normalizedText);
    }

    /*  ----------  backend router  ----------  */

    private boolean submitBackend(String identifier, String text) {
        if (isWindows)  return instruct('+', identifier + ";" + text);
        if (isLinux)    return submitPico(identifier, text);
        LOG.warn("No TTS backend for OS: {}", System.getProperty("os.name"));
        return false;
    }

    /*  ----------  Linux pico2wave pipeline  ----------  */

    private boolean submitPico(String identifier, String text) {
        if (text.isBlank()) {
            LOG.warn("Skipped TTS job: input is blank.");
            return false;
        }

        Path tmpDir  = Paths.get(System.getProperty("user.home"))
                            .resolve(".cache/Scarlet/tts");
        Path wavFile = tmpDir.resolve(identifier + ".wav");

        try {
            Files.createDirectories(tmpDir);

            List<String> cmd = List.of(
                "pico2wave", "-l", "en-US", "-w", wavFile.toString(), text
            );
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            Process p = pb.start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                br.lines().forEach(l -> LOG.debug("pico2wave: {}", l));
            }
            int exit = p.waitFor();
            if (exit != 0 || Files.size(wavFile) == 0) {
                LOG.warn("pico2wave failed or silent (exit {})", exit);
                return false;
            }

            listener.tts_ready(identifier, wavFile.toFile());
            wavFile.toFile().deleteOnExit();
            return true;

        } catch (Exception ex) {
            LOG.error("TTS job failed", ex);
            return false;
        }
    }

    /*  ----------  voice / output helpers  ----------  */

    public List<String> getInstalledVoices() {
        if (isLinux) {
            try {
                Process p = new ProcessBuilder("pico2wave", "-l", "en-US", "-w", "/dev/null", "x")
                                .redirectError(ProcessBuilder.Redirect.INHERIT)
                                .start();
                p.waitFor();
                return List.of("en-US");   // pico has one voice per language
            } catch (Exception ex) {
                LOG.warn("Could not probe pico2wave", ex);
                return List.of("en-US");
            }
        }
        return Collections.unmodifiableList(installedVoices);   // Windows path unchanged
    }

    public synchronized void selectVoiceLater(String name) {
        this.pendingVoiceSelection = name;
    }

    synchronized void instructPendingVoice() {
        String name = this.pendingVoiceSelection;
        if (name == null) return;
        this.pendingVoiceSelection = null;
        this.selectVoice(name);
    }

    public boolean selectVoice(String name) {
        if (isLinux) {
            LOG.info("Set pico2wave voice to '{}'", name);
            this.selectedVoice = name;
            return true;
        }
        if (!this.installedVoices.contains(name))
            return true;
        return instruct('@', name);
    }

    /*  ----------  Windows SAPI output device  ----------  */

    private boolean isToDefaultAudio = false;

    public boolean isOutputToDefaultAudioDevice() {
        return this.isToDefaultAudio;
    }

    public boolean setOutputToDefaultAudioDevice(boolean isToDefaultAudio) {
        if (isLinux) return false;   // Linux always uses default ALSA device
        if (!isWindows || this.stdin == null) {
            LOG.warn("TTSService: stdin null or not Windows OS");
            return false;
        }
        this.isToDefaultAudio = isToDefaultAudio;
        return instruct('!', isToDefaultAudio ? "True" : "False");
    }

    /*  ----------  low-level Windows comms  ----------  */

    private synchronized boolean instruct(char op, String value) {
        if (!this.running || value == null) return false;
        this.stdin.println(op + value);
        this.stdin.flush();
        return !this.stdin.checkError();
    }

    /*  ----------  Windows voice enumeration thread  ----------  */

    static final Pattern identifierPattern = Pattern.compile("[a-zA-Z0-9\\-_]+"),
            pattern = Pattern.compile("tts_(?<id>[a-zA-Z0-9\\-_]+)_audio\\.wav");

    volatile boolean running;
    final File dir;
    final Listener listener;
    final List<String> installedVoices;

    Process proc;
    PrintStream stdin;
    InputStream stdout, stderr;
    Thread thread;
    String pendingVoiceSelection;

    void thread() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(this.stdout))) {
            this.listener.tts_init(this);
            String line;
            while (this.running && (line = in.readLine()) != null) {
                if (!line.isEmpty()) switch (line.charAt(0)) {
                    case '@':
                        String ivn = line.substring(1);
                        if (!this.installedVoices.contains(ivn))
                            this.installedVoices.add(ivn);
                        break;
                    case '+':
                        File file = new File(line.substring(1));
                        String name = file.getName();
                        Matcher matcher = pattern.matcher(name);
                        if (matcher.find()) {
                            String id = matcher.group("id");
                            boolean ok = file.isFile() && file.length() > 0L;
                            if (ok) try {
                                this.listener.tts_ready(id, file);
                                file.delete();
                            } catch (Exception ignored) {}
                        }
                        break;
                    default:
                        LOG.warn("TTSService subprocess stdout: " + line);
                }
            }
        } catch (IOException ioex) {
            LOG.error("Exception in TTSService thread", ioex);
        }
    }

    /*  ----------  shutdown  ----------  */

    @Override
    public synchronized void close() throws IOException {
        this.running = false;
        if (this.thread != null)
            this.thread.interrupt();
        MiscUtils.close(this.stdin);
        MiscUtils.close(this.stdout);
        MiscUtils.close(this.stderr);

        if (proc != null) {
            try {
                if (proc.waitFor(2, TimeUnit.SECONDS)) return;
            } catch (InterruptedException ignored) {}
            proc.destroy();
            try {
                if (proc.waitFor(2, TimeUnit.SECONDS)) return;
            } catch (InterruptedException ignored) {}
            proc.destroyForcibly();
        }
    }
}
