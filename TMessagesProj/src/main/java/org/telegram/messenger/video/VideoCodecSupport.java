package org.telegram.messenger.video;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.VideoEditedInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.rileychh.nekogram.NekoConfig;

public final class VideoCodecSupport {
    private VideoCodecSupport() {
    }

    public static final class EncodingPlan {
        public final String mime;
        public final String encoderName;
        public final int bitrate;
        public final int frameRate;
        /** Whether a later encoder candidate exists if this one fails. */
        public final boolean hasFallback;

        public EncodingPlan(String mime, String encoderName, int bitrate, int frameRate) {
            this(mime, encoderName, bitrate, frameRate, false);
        }

        private EncodingPlan(String mime, String encoderName, int bitrate, int frameRate, boolean hasFallback) {
            this.mime = mime;
            this.encoderName = encoderName;
            this.bitrate = bitrate;
            this.frameRate = normalizeFrameRate(frameRate);
            this.hasFallback = hasFallback;
        }

        public MediaFormat createFormat(int width, int height) {
            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger("max-bitrate", bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            return format;
        }
    }

    public static final class SourceInfo {
        public final String mime;
        public final int videoBitrate;
        public final long audioBytes;
        public final long durationUs;
        public final String audioMime;

        public SourceInfo(String mime, int videoBitrate, long audioBytes, long durationUs) {
            this(mime, videoBitrate, audioBytes, durationUs, null);
        }

        private SourceInfo(String mime, int videoBitrate, long audioBytes, long durationUs, String audioMime) {
            this.mime = mime;
            this.videoBitrate = videoBitrate;
            this.audioBytes = audioBytes;
            this.durationUs = durationUs;
            this.audioMime = audioMime;
        }
    }

    public static final class BitrateBudget {
        public final int bitrate;
        public final String mime;

        public BitrateBudget(int bitrate, String mime) {
            this.bitrate = bitrate;
            this.mime = mime;
        }

        public int forCodec(String outputMime) {
            int from = efficiency(mime);
            int to = efficiency(outputMime);
            if (bitrate <= 0 || from == 0 || to == 0 || from == to) {
                return bitrate;
            }
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1, (long) bitrate * to / from));
        }
    }

    private static int efficiency(String mime) {
        if ("video/avc".equals(mime)) return 100;
        if ("video/hevc".equals(mime)) return 80;
        if ("video/av01".equals(mime)) return 70;
        return 0;
    }

    public static BitrateBudget calculateBitrateBudget(int originalWidth, int originalHeight,
                                                      int width, int height, int requestedBitrate,
                                                      int originalBitrate, SourceInfo source) {
        if (requestedBitrate == -2) {
            return new BitrateBudget(-2, "video/avc");
        }
        int sourceRate = source != null && source.videoBitrate > 0 ? source.videoBitrate : originalBitrate;
        String sourceMime = source == null ? null : source.mime;
        BitrateBudget sourceBudget = new BitrateBudget(sourceRate, sourceMime);
        if (requestedBitrate <= 0) {
            return sourceRate > 0 && sourceBudget.forCodec("video/avc") < 921600
                    ? sourceBudget : new BitrateBudget(921600, "video/avc");
        }
        if (sourceRate <= 0) {
            return new BitrateBudget(requestedBitrate, sourceMime);
        }
        if (width == originalWidth && height == originalHeight) {
            // A lower explicit preset (e.g. automatic 4K at 12 Mb/s) is still AVC-based.
            boolean sourceDerived = originalBitrate > 0 && requestedBitrate == originalBitrate
                    || requestedBitrate >= sourceRate;
            return sourceDerived ? sourceBudget : new BitrateBudget(requestedBitrate, "video/avc");
        }

        boolean modeled = efficiency(sourceMime) != 0;
        int referenceRate = modeled ? sourceBudget.forCodec("video/avc") : sourceRate;
        String referenceMime = modeled ? "video/avc" : sourceMime;
        int minimumSide = Math.min(width, height);
        int maximum;
        double factor = 1;
        double minimumFactor = 1;
        if (minimumSide >= 2160) maximum = 12000000;
        else if (minimumSide >= 1440) maximum = 8000000;
        else if (minimumSide >= 1080) maximum = 6800000;
        else if (minimumSide >= 720) maximum = 2600000;
        else if (minimumSide >= 480) {
            maximum = 1000000;
            factor = .75;
            minimumFactor = .9;
        } else {
            maximum = 750000;
            factor = .6;
            minimumFactor = .7;
        }
        double scale = Math.min(originalWidth / (double) width, originalHeight / (double) height);
        int remeasured = Math.max(1, (int) Math.min(Integer.MAX_VALUE, referenceRate / scale * factor));
        int minimum = Math.max(1, (int) Math.min(Integer.MAX_VALUE, 2260000 * minimumFactor * width * (double) height / (1280 * 720)));
        if (referenceRate < minimum) {
            return new BitrateBudget(remeasured, referenceMime);
        }
        if (remeasured > maximum) {
            return new BitrateBudget(maximum, "video/avc");
        }
        return remeasured >= minimum ? new BitrateBudget(remeasured, referenceMime)
                : new BitrateBudget(minimum, "video/avc");
    }

    public static boolean isChatVideoEncoding(VideoEditedInfo info) {
        if (isChatVideoEncoding(info, true)) return true;
        if (!isChatVideo(info)) return false;
        SourceInfo source = readSourceInfo(info.originalPath, info.videoOffset);
        return source == null || !"video/avc".equals(source.mime);
    }

    public static boolean isChatVideoEncoding(VideoEditedInfo info, boolean sourceIsH264) {
        if (!isChatVideo(info)) {
            return false;
        }
        int width = info.rotationValue == 90 || info.rotationValue == 270 ? info.resultHeight : info.resultWidth;
        int height = info.rotationValue == 90 || info.rotationValue == 270 ? info.resultWidth : info.resultHeight;
        return info.isPhoto || !sourceIsH264 || info.cropState != null || info.mediaEntities != null || info.paintPath != null || info.filterState != null
                || width != info.originalWidth || height != info.originalHeight || info.rotationValue != 0 || info.startTime != -1 || !info.mixedSoundInfos.isEmpty();
    }

    private static boolean isChatVideo(VideoEditedInfo info) {
        return info != null && !info.isPhoto && !info.isStory && !info.roundVideo && !info.isSticker && info.avatarStartTime < 0 && info.bitrate != -2;
    }

    private static int getVideoEncodingDimension(VideoEditedInfo info, boolean width) {
        boolean rotated = info.rotationValue == 90 || info.rotationValue == 270;
        int dimension;
        if (!info.isPhoto && info.cropState != null && info.cropState.useMatrix == null) {
            dimension = width != rotated ? info.cropState.transformWidth : info.cropState.transformHeight;
        } else {
            dimension = width != rotated ? info.resultWidth : info.resultHeight;
        }
        if (info.isPhoto && (info.cropState == null || info.cropState.useMatrix == null)) {
            dimension = Math.round(dimension / 16.0f) * 16;
        }
        return dimension;
    }

    public static EncodingPlan getVideoEncodingPlan(VideoEditedInfo info) {
        return getVideoEncodingPlan(info, readSourceInfo(info.originalPath, info.videoOffset));
    }

    public static EncodingPlan getVideoEncodingPlan(VideoEditedInfo info, SourceInfo source) {
        int frameRate = normalizeFrameRate(info.framerate);
        if (!info.shouldLimitFps && frameRate > 40 && Math.min(info.resultWidth, info.resultHeight) <= 480) {
            frameRate = 30;
        }
        BitrateBudget budget = calculateBitrateBudget(
                info.originalWidth, info.originalHeight, info.resultWidth, info.resultHeight,
                info.bitrate, info.originalBitrate, source);
        return resolveEncodingPlan(getVideoEncodingDimension(info, true),
                getVideoEncodingDimension(info, false), frameRate, budget, info.videoOutputCodec);
    }

    public static long estimateVideoSize(VideoEditedInfo info, long durationMs, long audioBytes, SourceInfo source) {
        EncodingPlan plan = getVideoEncodingPlan(info, source);
        int bitrate = MediaController.extractRealEncoderBitrate(getVideoEncodingDimension(info, true), getVideoEncodingDimension(info, false), plan);
        boolean audibleSource = !info.muted && info.bitrate != -1 && info.volume > 0 && source != null && source.audioMime != null;
        boolean copyAudio = audibleSource && Math.abs(info.volume - 1f) < .001f
                && (info.mixedSoundInfos.isEmpty() && MediaController.AUDIO_MIME_TYPE.equals(source.audioMime) || "audio/mpeg".equals(source.audioMime));
        if (!copyAudio && (audibleSource || !info.mixedSoundInfos.isEmpty())) {
            audioBytes = (long) (durationMs / 1000.0 * AudioRecoder.DEFAULT_BIT_RATE / 8);
        } else if (info.muted || info.bitrate == -1 || info.volume <= 0) {
            audioBytes = 0;
        }
        return (long) (audioBytes + durationMs / 1000.0 * bitrate / 8);
    }

    public static int normalizeFrameRate(int frameRate) {
        return frameRate <= 0 ? 25 : Math.min(frameRate, 59);
    }

    public static EncodingPlan resolveEncodingPlan(int width, int height, int frameRate, BitrateBudget budget, int preference) {
        return resolveEncodingPlan(width, height, frameRate, budget, preference, 0);
    }

    /** Returns the encoder candidate at {@code candidate}, clamped to the last one. */
    public static EncodingPlan resolveEncodingPlan(int width, int height, int frameRate, BitrateBudget budget, int preference, int candidate) {
        List<EncodingPlan> plans = resolveEncodingPlans(width, height, frameRate, budget, preference);
        EncodingPlan plan = plans.get(Math.min(candidate, plans.size() - 1));
        return new EncodingPlan(plan.mime, plan.encoderName, plan.bitrate, plan.frameRate, candidate + 1 < plans.size());
    }

    /**
     * Encoders to try in order: hardware modern codecs, the platform H.264 encoder,
     * then software modern codecs. The list always ends with at least one H.264 plan.
     */
    private static List<EncodingPlan> resolveEncodingPlans(int width, int height, int frameRate, BitrateBudget budget, int preference) {
        int fps = normalizeFrameRate(frameRate);
        EncodingPlan platformAvc = new EncodingPlan("video/avc", null, budget.forCodec("video/avc"), fps);
        ArrayList<EncodingPlan> plans = new ArrayList<>();
        if (budget.bitrate <= 0 || preference == NekoConfig.VIDEO_OUTPUT_H264 || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            plans.add(platformAvc);
            return plans;
        }
        ArrayList<String> modern = new ArrayList<>();
        if (preference == NekoConfig.VIDEO_OUTPUT_AV1 || preference == NekoConfig.VIDEO_OUTPUT_AUTO) {
            modern.add("video/av01");
        }
        if (preference == NekoConfig.VIDEO_OUTPUT_HEVC || preference == NekoConfig.VIDEO_OUTPUT_AUTO) {
            modern.add("video/hevc");
        }
        for (String mime : modern) {
            addEncoderPlans(plans, width, height, fps, budget, mime, true);
        }
        plans.add(platformAvc);
        for (String mime : modern) {
            addEncoderPlans(plans, width, height, fps, budget, mime, false);
        }
        return plans;
    }

    private static void addEncoderPlans(List<EncodingPlan> plans, int width, int height, int fps, BitrateBudget budget, String mime, boolean hardware) {
        int targetBitrate = budget.forCodec(mime);
        MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
        format.setInteger("max-bitrate", targetBitrate);
        for (String name : findCodecs(format, true, hardware, true)) {
            plans.add(new EncodingPlan(mime, name, targetBitrate, fps));
        }
    }

    public static boolean hasHardwareEncoder(String mime) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, mime);
        return findHardwareCodec(format, true, false) != null;
    }

    public static String findHardwareCodec(MediaFormat format, boolean encoder) {
        return findHardwareCodec(format, encoder, true);
    }

    private static String findHardwareCodec(MediaFormat format, boolean encoder, boolean checkFormat) {
        List<String> names = findCodecs(format, encoder, true, checkFormat);
        return names.isEmpty() ? null : names.get(0);
    }

    private static List<String> findCodecs(MediaFormat format, boolean encoder, boolean hardware, boolean checkFormat) {
        ArrayList<String> names = new ArrayList<>();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return names;
        }
        String mime = format.getString(MediaFormat.KEY_MIME);
        for (MediaCodecInfo info : RegularCodecs.INFOS) {
            if (info.isEncoder() != encoder || info.isAlias()
                    || (hardware ? !info.isHardwareAccelerated() : !info.isSoftwareOnly())) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (!type.equalsIgnoreCase(mime)) {
                    continue;
                }
                MediaCodecInfo.CodecCapabilities capabilities = info.getCapabilitiesForType(type);
                boolean surface = false;
                for (int color : capabilities.colorFormats) {
                    if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                        surface = true;
                        break;
                    }
                }
                if (surface && (!checkFormat || capabilities.isFormatSupported(format))) {
                    names.add(info.getName());
                }
                break;
            }
        }
        return names;
    }

    private static final class RegularCodecs {
        static final MediaCodecInfo[] INFOS = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
    }

    private static final class Sources {
        static final Map<String, SourceInfo> CACHE = new LinkedHashMap<String, SourceInfo>(8, .75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, SourceInfo> entry) {
                return size() > 8;
            }
        };
    }

    public static SourceInfo readSourceInfo(String path, long offset) {
        if (path == null || path.isEmpty()) return null;
        File file = new File(path);
        long length = file.length();
        String key = path + "|" + offset + "|" + length + "|" + file.lastModified();
        synchronized (Sources.CACHE) {
            SourceInfo cached = Sources.CACHE.get(key);
            if (cached != null) return cached;
        }
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (offset > 0) {
                try (FileInputStream input = new FileInputStream(file)) {
                    extractor.setDataSource(input.getFD(), offset, length - offset);
                }
            } else {
                extractor.setDataSource(path);
            }
            SourceInfo source = sourceInfoFromExtractor(extractor, length - offset);
            if (source != null) {
                synchronized (Sources.CACHE) {
                    Sources.CACHE.put(key, source);
                }
            }
            return source;
        } catch (IOException | IllegalArgumentException e) {
            FileLog.e(e);
            return null;
        } finally {
            extractor.release();
        }
    }

    public static SourceInfo sourceInfoFromExtractor(MediaExtractor extractor, long sourceBytes) {
        MediaFormat video = null;
        MediaFormat audio = null;
        for (int i = 0; i < extractor.getTrackCount() && (video == null || audio == null); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (video == null && mime.startsWith("video/")) video = format;
            else if (audio == null && mime.startsWith("audio/")) audio = format;
        }
        if (video == null) return null;
        long durationUs = video.containsKey(MediaFormat.KEY_DURATION) ? video.getLong(MediaFormat.KEY_DURATION) : 0;
        long audioBytes = 0;
        if (audio != null && audio.containsKey(MediaFormat.KEY_BIT_RATE)) {
            long audioDurationUs = audio.containsKey(MediaFormat.KEY_DURATION) ? audio.getLong(MediaFormat.KEY_DURATION) : durationUs;
            audioBytes = (long) (audio.getInteger(MediaFormat.KEY_BIT_RATE) * (audioDurationUs / 8000000.0));
        }
        int videoBitrate = video.containsKey(MediaFormat.KEY_BIT_RATE) ? video.getInteger(MediaFormat.KEY_BIT_RATE) : 0;
        if (videoBitrate <= 0 && durationUs > 0 && sourceBytes > audioBytes) {
            videoBitrate = (int) Math.min(Integer.MAX_VALUE, (sourceBytes - audioBytes) * (8000000.0 / durationUs));
        }
        return new SourceInfo(video.getString(MediaFormat.KEY_MIME), videoBitrate, audioBytes, durationUs,
                audio == null ? null : audio.getString(MediaFormat.KEY_MIME));
    }

    public static boolean canEditAv1(String path, long offset) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return false;
        }
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (offset > 0) {
                try (FileInputStream input = new FileInputStream(path)) {
                    extractor.setDataSource(input.getFD(), offset, input.getChannel().size() - offset);
                }
            } else {
                extractor.setDataSource(path);
            }
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                if ("video/av01".equals(format.getString(MediaFormat.KEY_MIME))) {
                    return findHardwareCodec(format, false) != null;
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            FileLog.e(e);
        } finally {
            extractor.release();
        }
        return false;
    }
}
