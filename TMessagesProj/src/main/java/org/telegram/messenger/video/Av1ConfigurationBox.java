package org.telegram.messenger.video;

import com.googlecode.mp4parser.AbstractBox;

import java.nio.ByteBuffer;
import java.util.ArrayList;

/** AV1CodecConfigurationRecord built from Android's low-overhead sequence header OBUs. */
final class Av1ConfigurationBox extends AbstractBox {
    private static final int HEADER_SIZE = 4;

    private ByteBuffer record;

    Av1ConfigurationBox(ByteBuffer csd) {
        super("av1C");
        if (csd != null && csd.hasRemaining() && isAv1C(csd)) {
            _parseDetails(csd.duplicate());
        } else {
            record = configurationRecord(csd, false);
        }
    }

    static ByteBuffer preferCompleteCsd(ByteBuffer formatCsd, ByteBuffer previousCsd) {
        if (!needsSequenceHeader(formatCsd)) {
            return formatCsd;
        }
        return needsSequenceHeader(previousCsd) ? null : previousCsd;
    }

    static ByteBuffer copyCodecConfigIfNeeded(ByteBuffer formatCsd, ByteBuffer data, int offset, int size) {
        if (!needsSequenceHeader(formatCsd)) {
            return null;
        }
        ByteBuffer csd = bufferRegion(data, offset, size);
        if (needsSequenceHeader(csd)) {
            return null;
        }
        ByteBuffer copy = ByteBuffer.allocate(size);
        copy.put(csd);
        copy.flip();
        return copy;
    }

    static ByteBuffer csdForFirstSample(ByteBuffer csd, ByteBuffer sample, int offset, int size) {
        return needsSequenceHeader(csd) ? configurationRecord(bufferRegion(sample, offset, size), true) : csd;
    }

    private static boolean needsSequenceHeader(ByteBuffer csd) {
        if (csd == null || !csd.hasRemaining()) {
            return true;
        }
        // A header-only av1C is incomplete. All other nonempty inputs must pass the box parser.
        if (csd.remaining() == HEADER_SIZE && isAv1C(csd)) {
            presentationDelay(csd);
            return true;
        }
        return false;
    }

    private static boolean isAv1C(ByteBuffer csd) {
        return (csd.get(csd.position()) & 0xff) == 0x81;
    }

    private static ByteBuffer bufferRegion(ByteBuffer data, int offset, int size) {
        ByteBuffer region = data.duplicate();
        region.limit(offset + size);
        region.position(offset);
        return region;
    }

    @Override
    protected long getContentSize() {
        return record.remaining();
    }

    @Override
    protected void getContent(ByteBuffer target) {
        target.put(record.duplicate());
    }

    @Override
    protected void _parseDetails(ByteBuffer content) {
        if (content.remaining() < HEADER_SIZE || !isAv1C(content)) {
            throw invalid("invalid av1C version");
        }
        int delay = presentationDelay(content);
        ByteBuffer obus = content.duplicate();
        obus.position(obus.position() + HEADER_SIZE);
        ByteBuffer parsed = configurationRecord(obus, false);
        for (int i = 0; i < 3; i++) {
            if (parsed.get(i) != content.get(content.position() + i)) {
                throw invalid("av1C does not match sequence header");
            }
        }
        parsed.put(3, (byte) delay);
        record = parsed;
        content.position(content.limit());
    }

    private static int presentationDelay(ByteBuffer content) {
        // Initial presentation delay is optional container metadata, not sequence syntax.
        int delay = content.get(content.position() + 3) & 0xff;
        if ((delay & 0xe0) != 0 || ((delay & 0x10) == 0 && (delay & 0x0f) != 0)) {
            throw invalid("invalid av1C reserved bits");
        }
        return delay;
    }

    private static ByteBuffer configurationRecord(ByteBuffer csd, boolean sample) {
        if (csd == null || !csd.hasRemaining()) {
            throw invalid("missing csd-0 sequence header");
        }
        ByteBuffer input = csd.duplicate();
        ByteBuffer sequence = null;
        SequenceHeader header = null;
        ArrayList<ByteBuffer> metadata = new ArrayList<>();
        int configSize = HEADER_SIZE;
        while (input.hasRemaining()) {
            int start = input.position();
            int obuHeader = input.get() & 0xff;
            if ((obuHeader & 0x81) != 0 || (obuHeader & 2) == 0) {
                throw invalid("invalid OBU header or missing OBU size");
            }
            int type = (obuHeader >> 3) & 15;
            if ((obuHeader & 4) != 0) {
                if (!input.hasRemaining()) {
                    throw invalid("truncated OBU extension");
                }
                int extension = input.get() & 0xff;
                if ((extension & 7) != 0 || (type == 1 && extension != 0)) {
                    throw invalid("invalid OBU extension");
                }
            }
            long size = 0;
            boolean complete = false;
            for (int i = 0; i < 8; i++) {
                if (!input.hasRemaining()) {
                    throw invalid("truncated OBU size");
                }
                int value = input.get() & 0xff;
                size |= (long) (value & 0x7f) << (i * 7);
                if ((value & 0x80) == 0) {
                    complete = true;
                    break;
                }
            }
            if (!complete || size > input.remaining()) {
                throw invalid("invalid or truncated OBU payload");
            }
            int end = input.position() + (int) size;
            ByteBuffer payload = input.duplicate();
            payload.limit(end);
            ByteBuffer obu = input.duplicate();
            obu.position(start);
            obu.limit(end);
            if (type == 1) {
                if (sequence != null) {
                    throw invalid("multiple sequence headers in csd-0");
                }
                header = new SequenceHeader(new Bits(payload.slice()));
                sequence = obu.slice();
                configSize += sequence.remaining();
                if (sample) {
                    break;
                }
            } else if (type == 5) {
                if (size == 0) {
                    throw invalid("empty metadata OBU");
                }
                if (!sample) {
                    metadata.add(obu.slice());
                    configSize += obu.remaining();
                }
            } else if (type == 2) {
                if (size != 0) {
                    throw invalid("nonempty temporal delimiter");
                }
            } else if (type != 15) {
                throw invalid("unexpected OBU in csd-0");
            }
            input.position(end);
        }
        if (header == null) {
            throw invalid("missing sequence header OBU");
        }
        ByteBuffer result = ByteBuffer.allocate(configSize);
        result.put((byte) 0x81); // marker=1, version=1
        result.put((byte) ((header.profile << 5) | header.level));
        result.put((byte) ((header.tier << 7) | (header.highBitdepth << 6)
                | (header.twelveBit << 5) | (header.monochrome << 4)
                | (header.subsamplingX << 3) | (header.subsamplingY << 2) | header.chromaPosition));
        result.put((byte) 0); // reserved=0, initial_presentation_delay_present=0
        result.put(sequence);
        for (ByteBuffer obu : metadata) {
            result.put(obu);
        }
        result.flip();
        return result;
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid AV1 codec configuration: " + reason);
    }

    private static final class SequenceHeader {
        int profile;
        int level;
        int tier;
        int highBitdepth;
        int twelveBit;
        int monochrome;
        int subsamplingX;
        int subsamplingY;
        int chromaPosition;

        SequenceHeader(Bits bits) {
            profile = bits.read(3);
            if (profile > 2) {
                throw invalid("reserved sequence profile");
            }
            boolean stillPicture = bits.flag();
            boolean reduced = bits.flag();
            if (reduced && !stillPicture) {
                throw invalid("reduced header without still_picture");
            }
            if (reduced) {
                level = readLevel(bits);
            } else {
                boolean decoderModel = false;
                int delayBits = 0;
                if (bits.flag()) { // timing_info_present_flag
                    if (bits.readUnsigned32() == 0 || bits.readUnsigned32() == 0) {
                        throw invalid("zero timing interval or time scale");
                    }
                    if (bits.flag()) {
                        bits.uvlc();
                    }
                    decoderModel = bits.flag();
                    if (decoderModel) {
                        delayBits = bits.read(5) + 1;
                        if (bits.readUnsigned32() == 0) {
                            throw invalid("zero decoding interval");
                        }
                        bits.skip(10);
                    }
                }
                boolean initialDelay = bits.flag();
                int operatingPoints = bits.read(5) + 1;
                for (int i = 0; i < operatingPoints; i++) {
                    bits.skip(12); // operating_point_idc
                    int opLevel = readLevel(bits);
                    int opTier = opLevel > 7 ? bits.read(1) : 0;
                    if (i == 0) {
                        level = opLevel;
                        tier = opTier;
                    }
                    if (decoderModel && bits.flag()) {
                        bits.skip(2 * delayBits + 1);
                    }
                    if (initialDelay && bits.flag()) {
                        bits.skip(4);
                    }
                }
            }
            int widthBits = bits.read(4) + 1;
            int heightBits = bits.read(4) + 1;
            bits.skip(widthBits + heightBits);
            if (!reduced && bits.flag()) { // frame_id_numbers_present_flag
                int deltaLength = bits.read(4) + 2;
                int additionalLength = bits.read(3) + 1;
                if (deltaLength + additionalLength > 16) {
                    throw invalid("invalid frame ID length");
                }
            }
            bits.skip(3); // superblock, filter_intra, intra_edge_filter
            if (!reduced) {
                bits.skip(4); // interintra, masked_compound, warped_motion, dual_filter
                boolean orderHint = bits.flag();
                if (orderHint) {
                    bits.skip(2); // jnt_comp, ref_frame_mvs
                }
                int screenContent = bits.flag() ? 2 : bits.read(1);
                if (screenContent > 0 && !bits.flag()) {
                    bits.skip(1); // seq_force_integer_mv
                }
                if (orderHint) {
                    bits.skip(3);
                }
            }
            bits.skip(3); // superres, cdef, restoration
            readColorConfig(bits);
            bits.skip(1); // film_grain_params_present
            bits.trailingBits();
        }

        private static int readLevel(Bits bits) {
            int value = bits.read(5);
            if (value > 23 && value != 31) {
                throw invalid("reserved sequence level");
            }
            return value;
        }

        private void readColorConfig(Bits bits) {
            highBitdepth = bits.read(1);
            twelveBit = profile == 2 && highBitdepth != 0 ? bits.read(1) : 0;
            monochrome = profile == 1 ? 0 : bits.read(1);
            int primaries = 2;
            int transfer = 2;
            int matrix = 2;
            if (bits.flag()) {
                primaries = bits.read(8);
                transfer = bits.read(8);
                matrix = bits.read(8);
            }
            if (monochrome != 0) {
                bits.skip(1); // color_range
                subsamplingX = subsamplingY = 1;
                return; // separate_uv_delta_q is inferred, not coded, for monochrome
            }
            if (primaries == 1 && transfer == 13 && matrix == 0) {
                if (profile != 1 && !(profile == 2 && twelveBit != 0)) {
                    throw invalid("RGB color configuration incompatible with profile");
                }
            } else {
                bits.skip(1); // color_range
                if (profile == 0) {
                    subsamplingX = subsamplingY = 1;
                } else if (profile == 2) {
                    subsamplingX = twelveBit != 0 ? bits.read(1) : 1;
                    subsamplingY = twelveBit != 0 && subsamplingX != 0 ? bits.read(1) : 0;
                }
                if (subsamplingX != 0 && subsamplingY != 0) {
                    chromaPosition = bits.read(2);
                    if (chromaPosition == 3) {
                        throw invalid("reserved chroma sample position");
                    }
                }
                if (matrix == 0 && (subsamplingX != 0 || subsamplingY != 0)) {
                    throw invalid("identity color matrix with subsampled chroma");
                }
            }
            bits.skip(1); // separate_uv_delta_q
        }
    }

    private static final class Bits {
        private final ByteBuffer data;
        private long position;

        Bits(ByteBuffer data) {
            this.data = data;
        }

        int read(int count) {
            require(count);
            int value = 0;
            for (int i = 0; i < count; i++, position++) {
                value = (value << 1) | ((data.get((int) (position >> 3)) >> (7 - (position & 7))) & 1);
            }
            return value;
        }

        long readUnsigned32() {
            return read(32) & 0xffffffffL;
        }

        boolean flag() {
            return read(1) != 0;
        }

        void skip(int count) {
            require(count);
            position += count;
        }

        void uvlc() {
            int leadingZeros = 0;
            while (!flag()) {
                if (++leadingZeros == 32) {
                    throw invalid("invalid timing UVLC");
                }
            }
            skip(leadingZeros);
        }

        void trailingBits() {
            if (!flag()) {
                throw invalid("missing sequence header trailing bit");
            }
            while (position < (long) data.limit() * 8) {
                if (flag()) {
                    throw invalid("nonzero sequence header padding");
                }
            }
        }

        private void require(int count) {
            if (position + count > (long) data.limit() * 8) {
                throw invalid("truncated sequence header");
            }
        }
    }
}
