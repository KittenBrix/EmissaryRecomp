package net.brawlonline.emissary;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Android's own records of how the app's processes ended (ActivityManager.getHistoricalProcessExitReasons), as text for
 * the logs zip (LauncherGame.logsZip appends it to logcat.txt): the launcher's process and the game's (":game"). A
 * native crash's record carries the system's tombstone, which outlives logcat's ring buffer: from Android 12 it is a
 * protobuf (system/core/debuggerd/proto/tombstone.proto), read here for the signal, the abort message, the cause and
 * the crashing thread's backtrace; on Android 11 it is text already. An ANR's record carries the threads' stacks.
 */
final class CrashRecords {
    private CrashRecords() {}

    /** The most records read, newest first. */
    private static final int MAX_RECORDS = 12;
    /** The most frames of a backtrace written. */
    private static final int MAX_FRAMES = 64;
    /** The most bytes of a record's trace read. */
    private static final int MAX_TRACE_BYTES = 4 << 20;
    /** The most characters of an ANR's or a text tombstone's trace written. */
    private static final int MAX_TEXT_TRACE = 200_000;

    /** Exit codes for the launcher's CLOSED event (handle_dolphin_exit_code.ts): a game that crashed, one that hung. */
    static final int GAME_CRASHED = 0xA0, GAME_NOT_RESPONDING = 0xA1;

    /**
     * How a game process (Dolphin's ":dolphin", EmissaryRecomp's ":game") ended since `since` (ms): GAME_CRASHED for a
     * Java or native crash, GAME_NOT_RESPONDING for an ANR, else 0. From lanehdh1-lab's Brawl Online Android app
     * (BrawlCrashNotice.kt), which offers its diagnostic report after a crash.
     */
    static int gameCrash(Context c, long since) {
        try {
            final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null || since <= 0) return 0;
            for (ApplicationExitInfo e : am.getHistoricalProcessExitReasons(c.getPackageName(), 0, MAX_RECORDS)) {
                if (e.getTimestamp() < since) break; // newest first
                final String process = e.getProcessName();
                if (process == null || !(process.endsWith(":dolphin") || process.endsWith(":game"))) continue;
                switch (e.getReason()) {
                    case ApplicationExitInfo.REASON_CRASH:
                    case ApplicationExitInfo.REASON_CRASH_NATIVE:
                        return GAME_CRASHED;
                    case ApplicationExitInfo.REASON_ANR:
                        return GAME_NOT_RESPONDING;
                    default:
                        break;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    static String text(Context c) {
        final StringBuilder out = new StringBuilder();
        out.append("\n\n========== Android crash records (ApplicationExitInfo, newest first) ==========\n");
        try {
            final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            final List<ApplicationExitInfo> exits =
                    am != null ? am.getHistoricalProcessExitReasons(c.getPackageName(), 0, MAX_RECORDS) : new ArrayList<>();
            if (exits.isEmpty()) out.append("(none recorded)\n");
            final SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US);
            for (ApplicationExitInfo e : exits) {
                out.append("\n--- ").append(time.format(new Date(e.getTimestamp())))
                        .append("  ").append(e.getProcessName()).append(" (pid ").append(e.getPid()).append(")  ")
                        .append(reasonName(e.getReason())).append(" ---\n");
                if (e.getDescription() != null) out.append("Description: ").append(e.getDescription()).append('\n');
                out.append("Status: ").append(e.getStatus())
                        .append("  Importance: ").append(e.getImportance())
                        .append("  PSS: ").append(e.getPss() >> 10).append(" MB")
                        .append("  RSS: ").append(e.getRss() >> 10).append(" MB\n");
                final int reason = e.getReason();
                if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE || reason == ApplicationExitInfo.REASON_ANR) {
                    trace(out, e, reason == ApplicationExitInfo.REASON_CRASH_NATIVE);
                }
            }
        } catch (Throwable t) {
            out.append("Could not read the crash records: ").append(t).append('\n');
        }
        return out.toString();
    }

    private static void trace(StringBuilder out, ApplicationExitInfo e, boolean nativeCrash) {
        final byte[] trace;
        try (InputStream in = e.getTraceInputStream()) {
            if (in == null) {
                out.append("(no trace kept)\n");
                return;
            }
            trace = readAll(in);
        } catch (IOException ex) {
            out.append("Trace unreadable: ").append(ex).append('\n');
            return;
        }
        if (nativeCrash && !looksLikeText(trace)) {
            try {
                Tombstone.write(out, trace);
                return;
            } catch (RuntimeException ex) {
                out.append("Tombstone unreadable (").append(ex).append("); ").append(trace.length).append(" bytes\n");
                return;
            }
        }
        String text = new String(trace, StandardCharsets.UTF_8);
        if (text.length() > MAX_TEXT_TRACE) text = text.substring(0, MAX_TEXT_TRACE) + "\n... (cut)";
        out.append(text).append('\n');
    }

    /** Android 11's tombstones and ANR traces are text; Android 12's tombstones are a protobuf. */
    private static boolean looksLikeText(byte[] data) {
        final int n = Math.min(data.length, 64);
        if (n == 0) return true;
        for (int i = 0; i < n; i++) {
            final int b = data[i] & 0xff;
            if (b < 0x09 || (b > 0x0d && b < 0x20)) return false;
        }
        return true;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0 && out.size() < MAX_TRACE_BYTES; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    static String reasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "exited by itself";
            case ApplicationExitInfo.REASON_SIGNALED: return "killed by a signal";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "killed for low memory";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH (Java)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH (native)";
            case ApplicationExitInfo.REASON_ANR: return "ANR (not responding)";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "failed to start";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission changed";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "killed for resource use";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "stopped by the user";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "user stopped";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "a dependency died";
            case ApplicationExitInfo.REASON_OTHER: return "killed by the system";
            case 14 /* REASON_FREEZER, API 33 */: return "frozen";
            case 15 /* REASON_PACKAGE_STATE_CHANGE, API 34 */: return "package state changed";
            case 16 /* REASON_PACKAGE_UPDATED, API 34 */: return "package updated";
            default: return "unknown (" + reason + ")";
        }
    }

    /**
     * Just enough of tombstone.proto to say what crashed. Field numbers (AOSP system/core/debuggerd/proto):
     * Tombstone{arch 1, build_fingerprint 2, timestamp 4, pid 5, tid 6, command_line 9, signal_info 10,
     * abort_message 14, causes 15, threads 16 (map: key 1, value 2)}; Signal{number 1, name 2, code 3, code_name 4,
     * has_fault_address 8, fault_address 9}; Cause{human_readable 1}; Thread{id 1, name 2, current_backtrace 4,
     * backtrace_note 7}; BacktraceFrame{rel_pc 1, pc 2, function_name 4, function_offset 5, file_name 6, build_id 8}.
     */
    static final class Tombstone {
        private static final String[] ARCH = {"arm32", "arm64", "x86", "x86_64", "riscv64", "none"};

        static void write(StringBuilder out, byte[] data) {
            final Proto t = new Proto(data, 0, data.length);
            long arch = -1, tid = 0;
            String fingerprint = null, timestamp = null, abort = null;
            final StringBuilder command = new StringBuilder();
            byte[] signal = null;
            final List<String> causes = new ArrayList<>();
            final List<byte[]> threads = new ArrayList<>();
            while (t.next()) {
                switch (t.field) {
                    case 1: arch = t.varint; break;
                    case 2: fingerprint = t.string(); break;
                    case 4: timestamp = t.string(); break;
                    case 6: tid = t.varint; break;
                    case 9: command.append(command.length() > 0 ? " " : "").append(t.string()); break;
                    case 10: signal = t.bytes(); break;
                    case 14: abort = t.string(); break;
                    case 15: {
                        final Proto cause = t.message();
                        while (cause.next()) if (cause.field == 1) causes.add(cause.string());
                        break;
                    }
                    case 16: {
                        final Proto entry = t.message();
                        while (entry.next()) if (entry.field == 2) threads.add(entry.bytes());
                        break;
                    }
                    default: break;
                }
            }
            out.append("Tombstone: ");
            if (timestamp != null) out.append(timestamp).append("  ");
            out.append(arch >= 0 && arch < ARCH.length ? ARCH[(int) arch] : "arch " + arch).append('\n');
            if (fingerprint != null) out.append("Build: ").append(fingerprint).append('\n');
            if (command.length() > 0) out.append("Command line: ").append(command).append('\n');
            if (signal != null) out.append(signalText(signal)).append('\n');
            if (abort != null && !abort.isEmpty()) out.append("Abort message: ").append(abort).append('\n');
            for (String cause : causes) out.append("Cause: ").append(cause).append('\n');
            boolean wrote = false;
            for (byte[] thread : threads) {
                if (threadId(thread) == tid) {
                    writeThread(out, thread);
                    wrote = true;
                }
            }
            if (!wrote) out.append("(the crashing thread ").append(tid).append(" has no backtrace in the tombstone)\n");
            out.append("Other threads: ").append(Math.max(0, threads.size() - (wrote ? 1 : 0))).append('\n');
        }

        private static String signalText(byte[] data) {
            final Proto s = new Proto(data, 0, data.length);
            long number = 0, code = 0, fault = 0;
            boolean hasFault = false;
            String name = "", codeName = "";
            while (s.next()) {
                switch (s.field) {
                    case 1: number = s.varint; break;
                    case 2: name = s.string(); break;
                    case 3: code = s.varint; break;
                    case 4: codeName = s.string(); break;
                    case 8: hasFault = s.varint != 0; break;
                    case 9: fault = s.varint; break;
                    default: break;
                }
            }
            return "Signal: " + number + " (" + name + "), code " + code + " (" + codeName + ")"
                    + (hasFault ? ", fault address 0x" + Long.toHexString(fault) : "");
        }

        private static long threadId(byte[] data) {
            final Proto p = new Proto(data, 0, data.length);
            while (p.next()) if (p.field == 1) return p.varint;
            return -1;
        }

        private static void writeThread(StringBuilder out, byte[] data) {
            final Proto p = new Proto(data, 0, data.length);
            long id = 0;
            String name = "";
            final List<String> notes = new ArrayList<>();
            final List<byte[]> frames = new ArrayList<>();
            while (p.next()) {
                switch (p.field) {
                    case 1: id = p.varint; break;
                    case 2: name = p.string(); break;
                    case 4: frames.add(p.bytes()); break;
                    case 7: notes.add(p.string()); break;
                    default: break;
                }
            }
            out.append("Crashing thread ").append(id).append(" \"").append(name).append("\":\n");
            for (String note : notes) out.append("  note: ").append(note).append('\n');
            for (int i = 0; i < frames.size() && i < MAX_FRAMES; i++) out.append(frameText(i, frames.get(i))).append('\n');
            if (frames.size() > MAX_FRAMES) out.append("  ... ").append(frames.size() - MAX_FRAMES).append(" more frames\n");
        }

        private static String frameText(int index, byte[] data) {
            final Proto f = new Proto(data, 0, data.length);
            long relPc = 0, offset = 0;
            String function = "", file = "", buildId = "";
            while (f.next()) {
                switch (f.field) {
                    case 1: relPc = f.varint; break;
                    case 4: function = f.string(); break;
                    case 5: offset = f.varint; break;
                    case 6: file = f.string(); break;
                    case 8: buildId = f.string(); break;
                    default: break;
                }
            }
            return String.format(Locale.US, "  #%02d pc %016x  %s%s%s", index, relPc, file,
                    function.isEmpty() ? "" : " (" + function + "+" + offset + ")",
                    buildId.isEmpty() ? "" : " (BuildId: " + buildId + ")");
        }
    }

    /** A protobuf reader over one message: next() steps to each field, its value in varint or bytes()/string(). */
    static final class Proto {
        private final byte[] data;
        private int pos;
        private final int end;
        int field;
        long varint;
        private int lenStart, lenEnd;

        Proto(byte[] data, int start, int end) {
            this.data = data;
            this.pos = start;
            this.end = end;
        }

        boolean next() {
            if (pos >= end) return false;
            final long key = readVarint();
            field = (int) (key >>> 3);
            switch ((int) (key & 7)) {
                case 0: varint = readVarint(); break;
                case 1: skip(8); break;
                case 2: {
                    final long len = readVarint();
                    if (len < 0 || len > end - pos) throw new IllegalStateException("bad length at " + pos);
                    lenStart = pos;
                    lenEnd = pos + (int) len;
                    pos = lenEnd;
                    break;
                }
                case 5: skip(4); break;
                default: throw new IllegalStateException("wire type " + (key & 7) + " at " + pos);
            }
            return true;
        }

        byte[] bytes() {
            final byte[] out = new byte[lenEnd - lenStart];
            System.arraycopy(data, lenStart, out, 0, out.length);
            return out;
        }

        String string() { return new String(data, lenStart, lenEnd - lenStart, StandardCharsets.UTF_8); }

        Proto message() { return new Proto(data, lenStart, lenEnd); }

        private void skip(int n) {
            if (n > end - pos) throw new IllegalStateException("truncated at " + pos);
            pos += n;
        }

        private long readVarint() {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (pos >= end) throw new IllegalStateException("truncated varint");
                final byte b = data[pos++];
                result |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new IllegalStateException("varint too long");
        }
    }
}
