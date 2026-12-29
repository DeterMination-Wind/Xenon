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
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/// Binary wire codecs for the LanLink TCP (`LLK1`) and UDP (`LLKU`) relay
/// protocols.
///
/// TCP relay links begin with a fixed 25-byte big-endian handshake:
/// `magic("LLK1")[4] | linkType[1] | roomToken[16] | connId(uint32 BE)[4]`.
///
/// UDP relay datagrams begin with `magic("LLKU")[4] | type[1]`, followed by
/// either the raw `roomToken` (`TYPE_REGISTER = 0x03`) or a big-endian
/// `sessionId(uint16 BE)[2]` and optional payload (`TYPE_DATA = 0x01`,
/// `TYPE_CLOSE = 0x02`).
@NotNullByDefault
public final class LanLinkFrames {

    /// Fixed size of the `LLK1` TCP relay handshake.
    public static final int TCP_HANDSHAKE_SIZE = 25;

    /// Fixed room-token slice length inside the `LLK1` handshake.
    public static final int TCP_TOKEN_LENGTH = 16;

    /// TCP link type for the newline-delimited JSON control channel.
    public static final byte LINK_CONTROL = 0x01;

    /// TCP link type for a bridged game connection.
    public static final byte LINK_DATA = 0x02;

    /// UDP datagram type carrying game payload bytes.
    public static final byte UDP_TYPE_DATA = 0x01;

    /// UDP datagram type notifying that a guest UDP session closed.
    public static final byte UDP_TYPE_CLOSE = 0x02;

    /// UDP datagram type registering the host tunnel with the relay node.
    public static final byte UDP_TYPE_REGISTER = 0x03;

    /// Minimum length of a `TYPE_DATA` or `TYPE_CLOSE` UDP frame.
    public static final int UDP_SESSION_HEADER_SIZE = 7;

    /// Maximum IPv4 UDP datagram payload size.
    public static final int UDP_MAX_PACKET = 65507;

    private static final byte[] TCP_MAGIC = {'L', 'L', 'K', '1'};
    private static final byte[] UDP_MAGIC = {'L', 'L', 'K', 'U'};

    /// Decoded `LLK1` TCP handshake.
    ///
    /// @param linkType  [#LINK_CONTROL] or [#LINK_DATA]
    /// @param roomToken 16-byte room token slice
    /// @param connId    connection id (`0` for control links)
    public record TcpHandshake(byte linkType, byte[] roomToken, int connId) {
    }

    /// Decoded `LLKU` UDP datagram.
    ///
    /// @param type      frame type (`0x01`, `0x02`, or `0x03`)
    /// @param sessionId unsigned 16-bit session id (`0` for register frames)
    /// @param payload   game payload for `TYPE_DATA`, room token for `TYPE_REGISTER`,
    ///                  or empty for `TYPE_CLOSE`
    public record UdpFrame(byte type, int sessionId, byte[] payload) {
    }

    private LanLinkFrames() {
    }

    /// Encodes a 25-byte `LLK1` TCP relay handshake.
    ///
    /// @param linkType  [#LINK_CONTROL] or [#LINK_DATA]
    /// @param roomToken room token bytes (truncated or zero-padded to 16 bytes)
    /// @param connId    connection id (`0` for control links)
    /// @return the 25-byte handshake
    public static byte[] encodeTcpHandshake(byte linkType, byte[] roomToken, int connId) {
        ByteBuffer buf = ByteBuffer.allocate(TCP_HANDSHAKE_SIZE).order(ByteOrder.BIG_ENDIAN);
        buf.put(TCP_MAGIC);
        buf.put(linkType);
        byte[] padded = new byte[TCP_TOKEN_LENGTH];
        System.arraycopy(roomToken, 0, padded, 0, Math.min(roomToken.length, TCP_TOKEN_LENGTH));
        buf.put(padded);
        buf.putInt(connId);
        return buf.array();
    }

    /// Decodes a 25-byte `LLK1` TCP relay handshake.
    ///
    /// @param data raw handshake bytes
    /// @return the decoded handshake
    /// @throws IllegalArgumentException when the length or magic is invalid
    public static TcpHandshake decodeTcpHandshake(byte[] data) {
        if (data.length != TCP_HANDSHAKE_SIZE) {
            throw new IllegalArgumentException("Expected 25-byte LLK1 handshake, got " + data.length);
        }
        if (!matchesMagic(data, TCP_MAGIC)) {
            throw new IllegalArgumentException("Invalid LLK1 magic");
        }
        byte linkType = data[4];
        byte[] token = Arrays.copyOfRange(data, 5, 5 + TCP_TOKEN_LENGTH);
        int connId = ByteBuffer.wrap(data, 21, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        return new TcpHandshake(linkType, token, connId);
    }

    /// Encodes an `LLKU` `TYPE_REGISTER` datagram.
    ///
    /// @param roomToken room token bytes
    /// @return the encoded datagram
    public static byte[] encodeUdpRegister(byte[] roomToken) {
        byte[] out = new byte[5 + roomToken.length];
        System.arraycopy(UDP_MAGIC, 0, out, 0, 4);
        out[4] = UDP_TYPE_REGISTER;
        System.arraycopy(roomToken, 0, out, 5, roomToken.length);
        return out;
    }

    /// Encodes an `LLKU` `TYPE_DATA` datagram.
    ///
    /// @param sessionId unsigned 16-bit session id
    /// @param payload   source buffer
    /// @param offset    payload offset
    /// @param length    payload length
    /// @return the encoded datagram
    public static byte[] encodeUdpData(int sessionId, byte[] payload, int offset, int length) {
        if (offset < 0 || length < 0 || offset + length > payload.length) {
            throw new IllegalArgumentException("Invalid payload slice");
        }
        byte[] out = new byte[UDP_SESSION_HEADER_SIZE + length];
        System.arraycopy(UDP_MAGIC, 0, out, 0, 4);
        out[4] = UDP_TYPE_DATA;
        out[5] = (byte) ((sessionId >>> 8) & 0xFF);
        out[6] = (byte) (sessionId & 0xFF);
        System.arraycopy(payload, offset, out, UDP_SESSION_HEADER_SIZE, length);
        return out;
    }

    /// Encodes an `LLKU` `TYPE_CLOSE` datagram.
    ///
    /// @param sessionId unsigned 16-bit session id
    /// @return the 7-byte datagram
    public static byte[] encodeUdpClose(int sessionId) {
        byte[] out = new byte[UDP_SESSION_HEADER_SIZE];
        System.arraycopy(UDP_MAGIC, 0, out, 0, 4);
        out[4] = UDP_TYPE_CLOSE;
        out[5] = (byte) ((sessionId >>> 8) & 0xFF);
        out[6] = (byte) (sessionId & 0xFF);
        return out;
    }

    /// Decodes an `LLKU` UDP datagram, returning `null` for malformed packets.
    ///
    /// @param packet raw datagram buffer
    /// @param length valid byte count in `packet`
    /// @return decoded frame, or `null` when invalid
    public static @Nullable UdpFrame decodeUdp(byte[] packet, int length) {
        if (length < 5 || length > packet.length || !matchesMagic(packet, UDP_MAGIC)) {
            return null;
        }
        byte type = packet[4];
        if (type == UDP_TYPE_REGISTER) {
            byte[] token = Arrays.copyOfRange(packet, 5, length);
            return new UdpFrame(type, 0, token);
        }
        if (type == UDP_TYPE_DATA || type == UDP_TYPE_CLOSE) {
            if (length < UDP_SESSION_HEADER_SIZE) {
                return null;
            }
            int sessionId = ((packet[5] & 0xFF) << 8) | (packet[6] & 0xFF);
            byte[] payload = type == UDP_TYPE_DATA
                    ? Arrays.copyOfRange(packet, UDP_SESSION_HEADER_SIZE, length)
                    : new byte[0];
            return new UdpFrame(type, sessionId, payload);
        }
        return null;
    }

    /// Parses a hexadecimal token string into raw bytes.
    ///
    /// @param hex hexadecimal string (whitespace ignored)
    /// @return decoded bytes
    /// @throws IllegalArgumentException when the string is not valid even-length hex
    public static byte[] hexToBytes(String hex) {
        String cleaned = hex.trim();
        if ((cleaned.length() & 1) != 0) {
            throw new IllegalArgumentException("Odd hex length: " + cleaned.length());
        }
        byte[] out = new byte[cleaned.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(cleaned.charAt(i * 2), 16);
            int lo = Character.digit(cleaned.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex character at index " + (i * 2));
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static boolean matchesMagic(byte[] data, byte[] magic) {
        return data.length >= magic.length
                && data[0] == magic[0]
                && data[1] == magic[1]
                && data[2] == magic[2]
                && data[3] == magic[3];
    }
}
