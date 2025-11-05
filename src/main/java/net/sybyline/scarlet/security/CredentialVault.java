package net.sybyline.scarlet.security;

import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.nio.file.attribute.PosixFilePermission;

public final class CredentialVault {

    private static final String ALG = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_LEN = 128;

    private final Path SCARLET_DIR;
    private final Path VAULT_FILE;
    private final Path MASTER_KEY_FILE;
    private final SecretKey masterKey;

    public CredentialVault(Path baseDir) throws GeneralSecurityException, IOException {
        this.SCARLET_DIR     = baseDir.toAbsolutePath();
        this.VAULT_FILE      = SCARLET_DIR.resolve("vault.dat");
        this.MASTER_KEY_FILE = SCARLET_DIR.resolve("master.key");
        ensureScarletDir();
        this.masterKey = loadOrCreateMasterKey();
    }

    /* ---------- public API ---------- */

    public void store(String key, String value) throws GeneralSecurityException, IOException {
        byte[] iv = secureRandom(GCM_IV_LEN);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_LEN, iv));
        byte[] cipherText = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));

        Map<String, String> map = loadEncryptedMap();
        map.put(key, Base64.getEncoder().encodeToString(join(iv, cipherText)));
        saveEncryptedMap(map);
    }

    public Optional<String> get(String key) throws GeneralSecurityException, IOException {
        Map<String, String> map = loadEncryptedMap();
        String combined = map.get(key);
        if (combined == null) return Optional.empty();

        byte[] ivAndCipher = Base64.getDecoder().decode(combined);
        byte[] iv   = Arrays.copyOfRange(ivAndCipher, 0, GCM_IV_LEN);
        byte[] cipherText = Arrays.copyOfRange(ivAndCipher, GCM_IV_LEN, ivAndCipher.length);

        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_LEN, iv));
        return Optional.of(new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8));
    }

    /* ---------- helpers ---------- */

    private void ensureScarletDir() throws IOException {
        if (Files.notExists(SCARLET_DIR)) Files.createDirectories(SCARLET_DIR);
    }

    private SecretKey loadOrCreateMasterKey() throws GeneralSecurityException, IOException {
        if (Files.exists(MASTER_KEY_FILE)) {
            byte[] encoded = Files.readAllBytes(MASTER_KEY_FILE);
            return new SecretKeySpec(encoded, ALG);
        }
        SecretKey key = generateMasterKey();
        Files.write(MASTER_KEY_FILE, key.getEncoded(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        // portable permission lock
        if (Files.getFileStore(MASTER_KEY_FILE).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(MASTER_KEY_FILE,
                                          Set.of(PosixFilePermission.OWNER_READ,
                                                 PosixFilePermission.OWNER_WRITE));
        } else {
            MASTER_KEY_FILE.toFile().setReadable(false, false);
            MASTER_KEY_FILE.toFile().setReadable(true, true);
            MASTER_KEY_FILE.toFile().setWritable(false, false);
            MASTER_KEY_FILE.toFile().setWritable(true, true);
        }
        return key;
    }

    private SecretKey generateMasterKey() throws NoSuchAlgorithmException {
        KeyGenerator kg = KeyGenerator.getInstance(ALG);
        kg.init(256);
        return kg.generateKey();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> loadEncryptedMap() throws IOException {
        if (Files.notExists(VAULT_FILE)) return new HashMap<>();
        try (ObjectInputStream ois = new ObjectInputStream(Files.newInputStream(VAULT_FILE))) {
            return (Map<String, String>) ois.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Corrupted vault file", e);
        }
    }

    private void saveEncryptedMap(Map<String, String> map) throws IOException {
        try (ObjectOutputStream oos = new ObjectOutputStream(
                Files.newOutputStream(VAULT_FILE, StandardOpenOption.CREATE,
                                      StandardOpenOption.TRUNCATE_EXISTING))) {
            oos.writeObject(map);
        }
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] c = new byte[a.length + b.length];
        System.arraycopy(a, 0, c, 0, a.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }

    private static byte[] secureRandom(int len) {
        byte[] buf = new byte[len];
        new SecureRandom().nextBytes(buf);
        return buf;
    }
}
