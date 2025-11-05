package net.sybyline.scarlet.util.tts.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.managers.AudioManager;

import org.jitsi.impl.neomedia.codec.audio.opus.Opus;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

//public class JavaSoundSender implements AudioSendHandler, Runnable {
public class JavaSoundSender {
    public static class WavAudioSendHandler implements AudioSendHandler, Closeable {
        private final AudioInputStream audioInputStream;
        private final long opusEncoder;
        private final ByteBuffer opusBuffer;
        private final byte[] pcmBuffer;

        public WavAudioSendHandler(File file) throws Exception {
            AudioInputStream inputStream = AudioSystem.getAudioInputStream(file);
            AudioFormat baseFormat = inputStream.getFormat();

            AudioFormat targetFormat = new AudioFormat(
                    AudioFormat.Encoding.PCM_SIGNED,
                    48000, 16, 2,
                    2 * 2, 48000, false
            );

            this.audioInputStream = AudioSystem.getAudioInputStream(targetFormat, inputStream);
            this.opusEncoder = Opus.encoder_create(48000, 2);
            this.opusBuffer = ByteBuffer.allocate(4000); // enough for one 20ms frame
            this.pcmBuffer = new byte[960 * 2 * 2]; // 20ms at 48kHz, stereo, 16-bit
        }

        @Override
        public boolean canProvide() {
            try {
                return audioInputStream.available() > 0;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public ByteBuffer provide20MsAudio() {
            try {
                int read = audioInputStream.read(pcmBuffer);
                if (read == -1) return null;

                opusBuffer.clear();
                byte[] encoded = Opus.encode(this.opusEncoder, this.pcmBuffer);
                opusBuffer.put(encoded);
                opusBuffer.flip();
                return opusBuffer;
            } catch (Exception e) {
                e.printStackTrace();
                return null;
            }
        }

        @Override
        public boolean isOpus() {
            return true; // we are providing Opus encoded audio
        }

        @Override
        public void close() throws IOException {
            Opus.encoder_destroy(this.opusEncoder);
        }
    }



    public static void main(String[] args) throws Exception {
        String token = "YOUR_BOT_TOKEN";
        String guildId = "YOUR_GUILD_ID";
        String voiceChannelId = "YOUR_VOICE_CHANNEL_ID";
        File audioFile = new File("audio.wav");

        var jda = JDABuilder.createDefault(token).build();
        jda.awaitReady();

        Guild guild = jda.getGuildById(guildId);
        if (guild == null) throw new IllegalArgumentException("Guild not found");
        VoiceChannel channel = guild.getVoiceChannelById(voiceChannelId);
        if (channel == null) throw new IllegalArgumentException("Voice channel not found");

        AudioManager audioManager = guild.getAudioManager();
        audioManager.setSendingHandler(new WavAudioSendHandler(audioFile));
        audioManager.openAudioConnection(channel);

        System.out.println("Playing audio...");
    }
}
