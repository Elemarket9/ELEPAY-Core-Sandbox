package com.elepay.rails.iso8583;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Strict, bounded ASCII field packager with binary or ASCII-hex primary/secondary bitmaps. */
public final class Iso8583Codec {
    public record Field(int length, int lengthDigits, boolean numeric) {
        public Field {
            if (length < 1 || length > 999 || lengthDigits < 0 || lengthDigits > 3
                    || lengthDigits == 1 || (lengthDigits == 2 && length > 99))
                throw new IllegalArgumentException("Invalid ISO field definition");
        }
    }
    public record Message(String mti, Map<Integer, String> fields) {
        public Message {
            if (mti == null || !mti.matches("[0-9]{4}")) throw invalid();
            fields = Map.copyOf(fields);
            if (fields.keySet().stream().anyMatch(i -> i < 2 || i > 128)) throw invalid();
        }
        public String get(int n) { return fields.get(n); }
        @Override public String toString() { return "ISO8583[fields=" + fields.keySet() + "]"; }
    }
    public enum Framing { BINARY_2, ASCII_4 }
    private final Map<Integer, Field> definitions;
    private final boolean hexBitmap;
    private final Framing framing;
    private final int maxFrame;

    public Iso8583Codec(Map<Integer, Field> definitions, boolean hexBitmap, Framing framing, int maxFrame) {
        this.definitions = Map.copyOf(definitions);
        this.hexBitmap = hexBitmap;
        this.framing = Objects.requireNonNull(framing);
        if (maxFrame < 16 || maxFrame > (framing == Framing.ASCII_4 ? 9999 : 65535)
                || definitions.keySet().stream().anyMatch(i -> i < 2 || i > 128)) throw invalid();
        this.maxFrame = maxFrame;
    }
    public byte[] encode(Message m) {
        byte[] bitmap = new byte[m.fields().keySet().stream().anyMatch(i -> i > 64) ? 16 : 8];
        if (bitmap.length == 16) bitmap[0] = (byte) 0x80;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(ascii(m.mti()));
        for (int i : m.fields().keySet()) bitmap[(i - 1) / 8] |= (byte) (0x80 >>> ((i - 1) % 8));
        out.writeBytes(hexBitmap ? ascii(HexFormat.of().withUpperCase().formatHex(bitmap)) : bitmap);
        for (int i : new TreeSet<>(m.fields().keySet())) {
            Field f = field(i);
            String value = m.get(i);
            byte[] b = ascii(value);
            validate(f, value);
            if (f.lengthDigits() != 0) out.writeBytes(ascii(decimal(b.length, f.lengthDigits())));
            out.writeBytes(b);
        }
        byte[] result = out.toByteArray();
        if (result.length > maxFrame) throw invalid();
        return result;
    }
    public Message decode(byte[] data) {
        if (data.length > maxFrame) throw invalid();
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        String mti = string(read(in, 4));
        byte[] first = bitmap(in);
        byte[] bits = first;
        if ((first[0] & 0x80) != 0) {
            bits = Arrays.copyOf(first, 16);
            System.arraycopy(bitmap(in), 0, bits, 8, 8);
            // No tertiary bitmap supported by this profile.
            if ((bits[8] & 0x80) != 0) throw invalid();
        }
        Map<Integer, String> values = new TreeMap<>();
        for (int i = 2; i <= bits.length * 8; i++) {
            if ((bits[(i - 1) / 8] & (0x80 >>> ((i - 1) % 8))) == 0) continue;
            Field f = field(i);
            int length = f.lengthDigits() == 0 ? f.length() : number(string(read(in, f.lengthDigits())));
            if (length < 1 || length > f.length()) throw invalid();
            String value = string(read(in, length));
            validate(f, value);
            values.put(i, value);
        }
        if (in.available() != 0) throw invalid();
        return new Message(mti, values);
    }
    public void writeFrame(OutputStream out, Message m) throws IOException {
        byte[] data = encode(m);
        if (framing == Framing.ASCII_4) out.write(ascii(decimal(data.length, 4)));
        else { out.write(data.length >>> 8); out.write(data.length & 255); }
        out.write(data);
        out.flush();
    }
    public Message readFrame(InputStream in) throws IOException {
        byte[] header = in.readNBytes(framing == Framing.ASCII_4 ? 4 : 2);
        if (header.length != (framing == Framing.ASCII_4 ? 4 : 2)) throw new EOFException();
        int size = framing == Framing.ASCII_4 ? number(string(header))
                : (Byte.toUnsignedInt(header[0]) << 8) | Byte.toUnsignedInt(header[1]);
        if (size < 12 || size > maxFrame) throw invalid();
        byte[] data = in.readNBytes(size);
        if (data.length != size) throw new EOFException();
        return decode(data);
    }
    public static String tlv(Map<String, String> tags) {
        StringBuilder b = new StringBuilder();
        new TreeMap<>(tags).forEach((tag, value) -> {
            if (!tag.matches("[A-Z0-9]{3}") || value.isEmpty()) throw invalid();
            b.append(tag).append(decimal(ascii(value).length, 3)).append(value);
        });
        return b.toString();
    }
    public static Map<String, String> parseTlv(String value) {
        if (value == null) return Map.of();
        ascii(value);
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < value.length();) {
            if (value.length() - i < 6) throw invalid();
            String tag = value.substring(i, i + 3);
            int length = number(value.substring(i + 3, i + 6));
            i += 6;
            if (!tag.matches("[A-Z0-9]{3}") || length < 1 || length > value.length() - i
                    || result.putIfAbsent(tag, value.substring(i, i + length)) != null) throw invalid();
            i += length;
        }
        return Map.copyOf(result);
    }
    private byte[] bitmap(ByteArrayInputStream in) {
        return hexBitmap ? HexFormat.of().parseHex(string(read(in, 16))) : read(in, 8);
    }
    private Field field(int i) { Field f = definitions.get(i); if (f == null || i == 65) throw invalid(); return f; }
    private static void validate(Field f, String v) {
        if (v.isEmpty() || v.length() > f.length() || (f.lengthDigits() == 0 && v.length() != f.length())
                || (f.numeric() && !v.matches("[0-9]+"))) throw invalid();
    }
    private static byte[] ascii(String s) {
        if (s == null || s.chars().anyMatch(c -> c < 32 || c > 126)) throw invalid();
        return s.getBytes(StandardCharsets.US_ASCII);
    }
    private static String string(byte[] b) { String s = new String(b, StandardCharsets.US_ASCII); ascii(s); return s; }
    private static byte[] read(ByteArrayInputStream in, int n) {
        byte[] b = new byte[n];
        if (in.read(b, 0, n) != n) throw invalid();
        return b;
    }
    private static int number(String s) { if (!s.matches("[0-9]+")) throw invalid(); return Integer.parseInt(s); }
    public static String decimal(long n, int width) {
        String s = Long.toString(n);
        if (n < 0 || s.length() > width) throw invalid();
        return "0".repeat(width - s.length()) + s;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid ISO 8583 frame or field"); }
}
