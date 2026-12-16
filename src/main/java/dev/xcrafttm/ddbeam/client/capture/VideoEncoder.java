package dev.xcrafttm.ddbeam.client.capture;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.BeamConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The H.264 / HEVC encoder for streaming a cast to other players.
 */
public final class VideoEncoder {
    public static final String H264 = "h264", HEVC = "hevc";
    /** The encoder found per codec ("" for none). */
    private static final Map<String, String> CHOSEN = new ConcurrentHashMap<>();
    /** The working Linux VAAPI render node discovered during probing. */
    private static volatile String chosenVaapiDevice;

    private VideoEncoder() {
    }

    public static synchronized void reset() {
        CHOSEN.clear();
        chosenVaapiDevice = null;
    }

    private static List<String> candidates(String codec) {
        boolean hevc = codec.equals(HEVC);
        return switch (Sources.os()) {
            case "windows" -> hevc ? List.of("hevc_nvenc", "hevc_amf", "hevc_qsv", "hevc_mf")
                    : List.of("h264_nvenc", "h264_amf", "h264_qsv", "h264_mf", "libx264");
            case "mac" -> hevc ? List.of("hevc_videotoolbox") : List.of("h264_videotoolbox", "libx264");
            default -> hevc ? List.of("hevc_nvenc", "hevc_vaapi") : List.of("h264_nvenc", "h264_vaapi", "libx264");
        };
    }

    /** The codec an encoder writes. */
    public static String codecOf(String encoder) {
        String e = encoder == null ? "" : encoder.toLowerCase(Locale.ROOT);
        return (e.startsWith("hevc") || e.contains("hevc") || e.contains("265")) ? HEVC : H264;
    }

    /** All candidate VAAPI render nodes on Linux (handles hybrid-GPU laptops where renderD128 is NVIDIA). */
    private static List<String> vaapiDevices() {
        String configured = System.getProperty("ddbeam.vaapiDevice");
        if (configured != null && !configured.isBlank()) return List.of(configured);
        List<String> nodes = new ArrayList<>();
        for (int i = 128; i < 136; i++) {
            File node = new File("/dev/dri/renderD" + i);
            if (node.exists() && node.canRead()) nodes.add(node.getPath());
        }
        if (nodes.isEmpty()) nodes.add("/dev/dri/renderD128");
        return nodes;
    }

    private static String vaapiDevice() {
        String dev = chosenVaapiDevice;
        return dev != null ? dev : vaapiDevices().get(0);
    }

    /** The H.264 encoder to use, null when this FFmpeg can encode no H.264 at all. Blocks: not on the render thread. */
    public static String get() {
        return get(H264);
    }

    /** The encoder for [codec], null when there is none. Blocks: not on the render thread. */
    public static synchronized String get(String codec) {
        String configured = BeamConfig.get().streamEncoder;
        if (configured != null && !configured.isBlank() && !configured.equals("auto")) {
            return codecOf(configured).equals(codec) ? configured : null;
        }
        String found = CHOSEN.get(codec);
        if (found != null) return found.isEmpty() ? null : found;
        String chosen = null;
        for (String encoder : candidates(codec)) {
            if (encoder.endsWith("_vaapi")) {
                for (String node : vaapiDevices()) {
                    if (probeEncoder(encoder, List.of("-vaapi_device", node))) {
                        chosenVaapiDevice = node;
                        chosen = encoder;
                        break;
                    }
                }
                if (chosen != null) break;
            } else if (probeEncoder(encoder, List.of())) {
                chosen = encoder;
                break;
            }
        }
        CHOSEN.put(codec, chosen == null ? "" : chosen);
        DdBeam.LOGGER.info("Stream encoder for {}: {}", codec, chosen == null ? "none" : chosen);
        return chosen;
    }

    private static boolean probeEncoder(String encoder, List<String> extraDeviceArgs) {
        try {
            List<String> args = new ArrayList<>(List.of("-loglevel", "error"));
            args.addAll(extraDeviceArgs);
            args.addAll(List.of("-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-frames:v", "5",
                    "-vf", "format=" + inputFormat(encoder)));
            args.addAll(options(encoder, 2000, 30));
            args.addAll(List.of("-f", "null", "-"));
            // Check actual exit code (not output.isBlank()): libva/Mesa write info lines to stderr even on success,
            // while crashing/timing-out encoders can produce blank output.
            Ffmpeg.Result res = Ffmpeg.runResult(args, 10_000);
            if (res.ok()) return true;
            DdBeam.LOGGER.info("Encoder {} not usable (exit {}, timedOut={}): {}", encoder, res.exitCode(), res.timedOut(),
                    res.output().lines().findFirst().orElse(""));
        } catch (Exception e) {
            DdBeam.LOGGER.info("Encoder {} not usable: {}", encoder, e.toString());
        }
        return false;
    }

    /** FFmpeg arguments that go before the inputs (a hardware device the encoder needs). */
    public static List<String> deviceArgs(String encoder) {
        return encoder.endsWith("_vaapi") ? List.of("-vaapi_device", vaapiDevice()) : List.of();
    }

    /** The end of the filter chain that feeds the encoder: its pixel format (and the upload to the GPU for VAAPI). */
    public static String inputFormat(String encoder) {
        if (encoder.endsWith("_vaapi")) return "nv12,hwupload";
        return encoder.endsWith("_mf") ? "nv12" : "yuv420p";
    }

    /** Bits per second for a picture: about 12 Mbit/s for 1440p60, at least 2.5 Mbit/s. */
    public static int bitrateKbps(int width, int height, int fps) {
        int configured = BeamConfig.get().streamBitrateKbps;
        if (configured > 0) return configured;
        return (int) Math.max(2500, Math.min(25_000, (long) width * height * fps * 0.055 / 1000));
    }

    public static List<String> options(String encoder, int kbps, int fps) {
        String cap = kbps + "k", average = Math.max(300, kbps * 3 / 5) + "k", buffer = Math.max(500, kbps / 2) + "k";
        String gop = Integer.toString(Math.max(2, fps * 2));
        boolean hevc = codecOf(encoder).equals(HEVC);
        List<String> args = new ArrayList<>(List.of("-c:v", encoder));
        switch (encoder.substring(encoder.indexOf('_') + 1)) {
            case "nvenc" -> args.addAll(List.of("-preset", "p4", "-tune", "ll", "-rc", "vbr", "-cq", hevc ? "26" : "23", "-forced-idr", "1"));
            case "amf" -> args.addAll(List.of("-usage", "lowlatency", "-rc", "vbr_peak"));
            case "qsv" -> args.addAll(List.of("-preset", "veryfast", "-look_ahead", "0"));
            case "mf" -> args.addAll(List.of("-hw_encoding", "1", "-rate_control", "pc_vbr", "-scenario", "display_remoting"));
            case "vaapi" -> args.addAll(List.of("-rc_mode", "VBR"));
            case "videotoolbox" -> args.addAll(List.of("-realtime", "1"));
            case "libx264" -> args.addAll(List.of("-preset", "veryfast", "-tune", "zerolatency", "-crf", "23"));
            default -> {
            }
        }
        if (!encoder.equals("libx264")) args.addAll(List.of("-b:v", average));
        args.addAll(List.of("-maxrate", cap, "-bufsize", buffer, "-g", gop, "-bf", "0"));
        return args;
    }
}
