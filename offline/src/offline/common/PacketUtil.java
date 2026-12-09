package offline.common;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * Wire-format helper matching open.batoru.networking.PacketParser & UtilHash.
 * Format: TOKEN$MD5_HEX_UPPER#arg0|arg1|...
 */
public final class PacketUtil {

    public static String md5Upper(String data) {
        if (data == null || data.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data.getBytes(StandardCharsets.UTF_8));
            return String.format("%032X", new BigInteger(1, digest));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    public static String buildPacket(String token, String data) {
        if (data == null) data = "";
        String checksum = md5Upper(data);
        return token + "$" + checksum + "#" + data;
    }

    public static String buildPacketArgs(String token, Object... args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(args[i] == null ? "" : args[i].toString());
        }
        return buildPacket(token, sb.toString());
    }

    public static String buildPacketList(String token, List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(args.get(i) == null ? "" : args.get(i));
        }
        return buildPacket(token, sb.toString());
    }

    public static ParsedPacket parse(String raw) {
        if (raw == null) return null;
        int dollar = raw.indexOf('$');
        if (dollar < 0) return null;
        String token = raw.substring(0, dollar);
        int hash = raw.indexOf('#', dollar + 1);
        String data;
        boolean checksumOk = false;
        if (hash >= 0) {
            String checksum = raw.substring(dollar + 1, hash);
            data = raw.substring(hash + 1);
            checksumOk = checksum.equals(md5Upper(data));
        } else {
            data = raw.substring(dollar + 1);
        }
        String[] parts = data.split("\\|", -1);
        List<String> args = new ArrayList<>(parts.length);
        for (String p : parts) {
            args.add(p);
        }
        return new ParsedPacket(token, data, args, checksumOk);
    }

    public static final class ParsedPacket {
        public final String token;
        public final String data;
        public final List<String> args;
        public final boolean checksumOk;

        public ParsedPacket(String token, String data, List<String> args, boolean checksumOk) {
            this.token = token;
            this.data = data;
            this.args = args;
            this.checksumOk = checksumOk;
        }

        public String arg(int i) {
            return (i >= 0 && i < args.size()) ? args.get(i) : null;
        }

        public int argCount() {
            return args.size();
        }

        @Override
        public String toString() {
            return token + "$" + data;
        }
    }

    private PacketUtil() {}
}
