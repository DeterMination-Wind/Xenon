/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.netplay.lanlink;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Tests `LLK1` TCP handshake and `LLKU` UDP datagram codecs.
@NotNullByDefault
public final class LanLinkFramesTest {

    @Test
    public void encodesAndDecodesTcpHandshake() {
        byte[] token = LanLinkFrames.hexToBytes("00112233445566778899aabbccddeeff");
        byte[] raw = LanLinkFrames.encodeTcpHandshake(LanLinkFrames.LINK_DATA, token, 42);
        assertEquals(LanLinkFrames.TCP_HANDSHAKE_SIZE, raw.length);

        LanLinkFrames.TcpHandshake decoded = LanLinkFrames.decodeTcpHandshake(raw);
        assertEquals(LanLinkFrames.LINK_DATA, decoded.linkType());
        assertArrayEquals(token, decoded.roomToken());
        assertEquals(42, decoded.connId());
    }

    @Test
    public void rejectsInvalidTcpHandshake() {
        assertThrows(IllegalArgumentException.class, () -> LanLinkFrames.decodeTcpHandshake(new byte[10]));
        byte[] badMagic = new byte[LanLinkFrames.TCP_HANDSHAKE_SIZE];
        assertThrows(IllegalArgumentException.class, () -> LanLinkFrames.decodeTcpHandshake(badMagic));
    }

    @Test
    public void encodesAndDecodesUdpFrames() {
        byte[] token = LanLinkFrames.hexToBytes("aabbccdd");
        byte[] reg = LanLinkFrames.encodeUdpRegister(token);
        LanLinkFrames.UdpFrame regFrame = LanLinkFrames.decodeUdp(reg, reg.length);
        assertNotNull(regFrame);
        assertEquals(LanLinkFrames.UDP_TYPE_REGISTER, regFrame.type());
        assertArrayEquals(token, regFrame.payload());

        byte[] payload = "mindustry-udp".getBytes(StandardCharsets.UTF_8);
        byte[] data = LanLinkFrames.encodeUdpData(0xBEEF, payload, 0, payload.length);
        LanLinkFrames.UdpFrame dataFrame = LanLinkFrames.decodeUdp(data, data.length);
        assertNotNull(dataFrame);
        assertEquals(LanLinkFrames.UDP_TYPE_DATA, dataFrame.type());
        assertEquals(0xBEEF, dataFrame.sessionId());
        assertArrayEquals(payload, dataFrame.payload());

        byte[] close = LanLinkFrames.encodeUdpClose(77);
        LanLinkFrames.UdpFrame closeFrame = LanLinkFrames.decodeUdp(close, close.length);
        assertNotNull(closeFrame);
        assertEquals(LanLinkFrames.UDP_TYPE_CLOSE, closeFrame.type());
        assertEquals(77, closeFrame.sessionId());
        assertEquals(0, closeFrame.payload().length);
    }

    @Test
    public void ignoresMalformedUdpPackets() {
        assertNull(LanLinkFrames.decodeUdp(new byte[3], 3));
        assertNull(LanLinkFrames.decodeUdp("XXXX\u0001\u0000\u0001".getBytes(StandardCharsets.ISO_8859_1), 7));
        assertNull(LanLinkFrames.decodeUdp("LLKU\u0001\u0000".getBytes(StandardCharsets.ISO_8859_1), 6));
        assertNull(LanLinkFrames.decodeUdp("LLKU\u007f\u0000\u0001".getBytes(StandardCharsets.ISO_8859_1), 7));
    }

    @Test
    public void rejectsBadHexTokens() {
        assertThrows(IllegalArgumentException.class, () -> LanLinkFrames.hexToBytes("abc"));
        assertThrows(IllegalArgumentException.class, () -> LanLinkFrames.hexToBytes("zz"));
    }
}
