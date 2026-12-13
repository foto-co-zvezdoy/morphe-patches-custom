/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal dependency-free Protobuf wire encoder and decoder matching the Yandex
 * voice-over-translation wire protocol from Nova-Video-Translate.
 */
final class YandexProto {

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_LENGTH_DELIMITED = 2;
    private static final int WIRE_FIXED32 = 5;

    private YandexProto() {}

    /**
     * A repeatable protobuf body writer: each {@link #writeTo} call must emit
     * exactly the same byte sequence (implementations seek their source file
     * first), so callers can run it twice - once into a hashing stream to sign
     * the body, once into the connection - without holding the body in memory.
     */
    interface BodyWriter {
        void writeTo(OutputStream out) throws IOException;
    }

    /** Number of bytes the unsigned varint encoding of {@code value} occupies. */
    static int varintSize(long value) {
        int size = 1;
        long remaining = value;
        while ((remaining & ~0x7FL) != 0L) {
            size++;
            remaining >>>= 7;
        }
        return size;
    }

    static void writeVarint(OutputStream out, long value) throws IOException {
        long remaining = value;
        while ((remaining & ~0x7FL) != 0L) {
            out.write((int) ((remaining & 0x7FL) | 0x80L));
            remaining >>>= 7;
        }
        out.write((int) remaining);
    }

    static void writeTag(OutputStream out, int fieldNumber, int wireType) throws IOException {
        writeVarint(out, ((long) fieldNumber << 3) | wireType);
    }

    static void writeVarintField(OutputStream out, int fieldNumber, long value) throws IOException {
        writeTag(out, fieldNumber, WIRE_VARINT);
        writeVarint(out, value);
    }

    /** Writes only the tag and length prefix of a length-delimited field. */
    static void writeBytesFieldHeader(OutputStream out, int fieldNumber, long length)
            throws IOException {
        writeTag(out, fieldNumber, WIRE_LENGTH_DELIMITED);
        writeVarint(out, length);
    }

    /** Writes a (small) string field directly - headers only, bodies stream separately. */
    static void writeStringField(OutputStream out, int fieldNumber, String value)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeBytesFieldHeader(out, fieldNumber, bytes.length);
        out.write(bytes);
    }

    static final class Encoder {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void writeVarintField(int fieldNumber, long value) {
            writeTag(fieldNumber, WIRE_VARINT);
            writeRawVarint64(value);
        }

        void writeBoolField(int fieldNumber, boolean value) {
            writeVarintField(fieldNumber, value ? 1L : 0L);
        }

        void writeDoubleField(int fieldNumber, double value) {
            writeTag(fieldNumber, WIRE_FIXED64);
            byte[] buf = ByteBuffer.allocate(8)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putDouble(value)
                    .array();
            out.write(buf, 0, 8);
        }

        void writeStringField(int fieldNumber, String value) {
            writeBytesField(fieldNumber, value.getBytes(StandardCharsets.UTF_8));
        }

        void writeBytesField(int fieldNumber, byte[] bytes) {
            writeTag(fieldNumber, WIRE_LENGTH_DELIMITED);
            writeRawVarint64(bytes.length);
            out.write(bytes, 0, bytes.length);
        }

        /** Writes only the tag and length prefix of a length-delimited field. */
        void writeBytesFieldHeader(int fieldNumber, long length) {
            writeTag(fieldNumber, WIRE_LENGTH_DELIMITED);
            writeRawVarint64(length);
        }

        /** Writes raw bytes without a tag, for streaming a field body in chunks. */
        void writeRawBytes(byte[] bytes, int offset, int length) {
            out.write(bytes, offset, length);
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }

        private void writeTag(int fieldNumber, int wireType) {
            writeRawVarint64(((long) fieldNumber << 3) | wireType);
        }

        private void writeRawVarint64(long value) {
            long v = value;
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
        }
    }

    static final class FieldValue {
        final int wireType;
        final long numericBits;
        @Nullable
        final byte[] bytes;

        FieldValue(int wireType, long numericBits, @Nullable byte[] bytes) {
            this.wireType = wireType;
            this.numericBits = numericBits;
            this.bytes = bytes;
        }
    }

    static final class DecodedMessage {
        private final Map<Integer, FieldValue> fields;

        DecodedMessage(Map<Integer, FieldValue> fields) {
            this.fields = fields;
        }

        @Nullable
        String getString(int fieldNumber) {
            byte[] bytes = getBytes(fieldNumber);
            if (bytes == null) {
                return null;
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }

        /** Raw bytes of a length-delimited field, or null when absent/not delimited. */
        @Nullable
        byte[] getBytes(int fieldNumber) {
            FieldValue fv = fields.get(fieldNumber);
            if (fv == null || fv.wireType != WIRE_LENGTH_DELIMITED) {
                return null;
            }
            return fv.bytes;
        }

        boolean hasField(int fieldNumber) {
            return fields.containsKey(fieldNumber);
        }

        long getLong(int fieldNumber, long defaultValue) {
            FieldValue fv = fields.get(fieldNumber);
            if (fv == null) return defaultValue;
            if (fv.wireType == WIRE_VARINT) return fv.numericBits;
            if (fv.wireType == WIRE_FIXED64) return (long) Double.longBitsToDouble(fv.numericBits);
            return defaultValue;
        }
    }

    static DecodedMessage decode(byte[] data) {
        Map<Integer, FieldValue> map = new HashMap<>();
        int pos = 0;
        int len = data.length;

        while (pos < len) {
            long[] tagRes = readVarint(data, pos);
            long tag = tagRes[0];
            pos = (int) tagRes[1];
            int fieldNumber = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7L);

            switch (wireType) {
                case WIRE_VARINT: {
                    long[] valRes = readVarint(data, pos);
                    pos = (int) valRes[1];
                    map.put(fieldNumber, new FieldValue(WIRE_VARINT, valRes[0], null));
                    break;
                }
                case WIRE_FIXED64: {
                    if (pos + 8 > len) return new DecodedMessage(map);
                    long bits = ByteBuffer.wrap(data, pos, 8)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .getLong();
                    pos += 8;
                    map.put(fieldNumber, new FieldValue(WIRE_FIXED64, bits, null));
                    break;
                }
                case WIRE_LENGTH_DELIMITED: {
                    long[] lenRes = readVarint(data, pos);
                    int byteLen = (int) lenRes[0];
                    pos = (int) lenRes[1];
                    if (byteLen < 0 || pos + byteLen > len) return new DecodedMessage(map);
                    byte[] slice = new byte[byteLen];
                    System.arraycopy(data, pos, slice, 0, byteLen);
                    pos += byteLen;
                    map.put(fieldNumber, new FieldValue(WIRE_LENGTH_DELIMITED, 0L, slice));
                    break;
                }
                case WIRE_FIXED32: {
                    if (pos + 4 > len) return new DecodedMessage(map);
                    pos += 4;
                    break;
                }
                default:
                    return new DecodedMessage(map);
            }
        }
        return new DecodedMessage(map);
    }

    private static long[] readVarint(byte[] data, int startPos) {
        long result = 0L;
        int shift = 0;
        int pos = startPos;
        while (pos < data.length && shift < 64) {
            int b = data[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        return new long[]{result, pos};
    }
}
