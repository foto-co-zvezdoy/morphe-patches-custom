/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class YandexProtoTest {

    @Test
    public void roundTripStringVarintBoolDouble() {
        YandexProto.Encoder enc = new YandexProto.Encoder();
        enc.writeStringField(1, "hello-вариант");
        enc.writeVarintField(2, 9876543210123L);
        enc.writeBoolField(3, true);
        enc.writeDoubleField(4, 123.5);
        enc.writeVarintField(5, 0L);
        enc.writeBytesField(6, new byte[]{1, 2, 3});

        YandexProto.DecodedMessage decoded = YandexProto.decode(enc.toByteArray());
        assertEquals("hello-вариант", decoded.getString(1));
        assertEquals(9876543210123L, decoded.getLong(2, -1L));
        assertEquals(1L, decoded.getLong(3, -1L));
        assertEquals(123L, decoded.getLong(4, -1L));
        assertEquals(0L, decoded.getLong(5, -1L));
        assertTrue(decoded.hasField(6));
        assertFalse(decoded.hasField(99));
        assertNull(decoded.getString(99));
        assertEquals(-7L, decoded.getLong(99, -7L));
    }

    @Test
    public void varintEdgeValuesRoundTrip() {
        long[] values = {0L, 1L, 127L, 128L, 300L, 1L << 40, Long.MAX_VALUE, -1L};
        for (long value : values) {
            YandexProto.Encoder enc = new YandexProto.Encoder();
            enc.writeVarintField(7, value);
            YandexProto.DecodedMessage decoded = YandexProto.decode(enc.toByteArray());
            assertEquals("value " + value, value, decoded.getLong(7, 42L));
        }
    }

    @Test
    public void emptyMessageDecodesToNoFields() {
        YandexProto.DecodedMessage decoded = YandexProto.decode(new byte[0]);
        assertFalse(decoded.hasField(1));
        assertNull(decoded.getString(1));
    }
}
