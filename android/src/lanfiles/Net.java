package lanfiles;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** Client side of the LanFiles protocol (same as the Windows version). */
final class Net {
    static final int TCP = 45678, UDP = 45679;
    static final String BAD_PIN = "Неверный пароль компьютера";

    interface Pins { String pinFor(String ip); }
    interface Progress { void on(String name, long done, long total); }

    static volatile Pins pins = ip -> "";

    static final class Entry {
        String name; boolean dir; long size;
        Entry(String name, boolean dir, long size) { this.name = name; this.dir = dir; this.size = size; }
    }

    static final class PinException extends IOException {
        PinException() { super(L.t("Wrong computer password", "Неверный пароль компьютера")); }
    }

    static final class Canceled extends IOException {
        Canceled() { super(L.t("Canceled", "Отменено")); }
    }

    /** The other computer answered with an error (the connection itself is fine). */
    static final class RefusedException extends IOException {
        RefusedException(String m) { super(m); }
    }

    /** An older version that does not know the command; it answers in its own language. */
    static boolean isUnknown(IOException e) { return "Unknown command".equals(e.getMessage()) || "Неизвестная команда".equals(e.getMessage()); }

    /** .NET ticks, the date format of the protocol; 0 = unknown. */
    static long ticks(long millis) { return millis <= 0 ? 0 : millis * 10000L + 621355968000000000L; }
    static long millis(long ticks) { return ticks <= 621355968000000000L ? 0 : (ticks - 621355968000000000L) / 10000L; }

    /** One transfer: lets the user cancel it and counts its files. */
    static final class Cancel {
        volatile boolean canceled;
        volatile int files, no; // files: how many the whole transfer has, 0 = unknown
        volatile long bytes, done;
        final List<String> skipped = new ArrayList<>(); // could not be read, the rest was still transferred
        private Socket sock;

        synchronized void attach(Socket s) throws IOException {
            if (canceled) { s.close(); throw new Canceled(); }
            sock = s;
        }

        synchronized void cancel() {
            canceled = true;
            try { if (sock != null) sock.close(); } catch (IOException ignored) { }
        }
    }

    static final class Conn implements Closeable {
        final Socket s = new Socket();
        final Wire w;
        final Cancel cancel;

        Conn(String ip, String cmd, String rel, Cancel c) throws IOException {
            cancel = c;
            if (c != null) c.attach(s);
            try { s.connect(new InetSocketAddress(ip, TCP), 5000); }
            catch (IOException e) {
                s.close();
                if (c != null && c.canceled) throw new Canceled();
                throw new IOException(L.t("Computer ", "Компьютер ") + ip + L.t(" is not responding", " не отвечает"));
            }
            s.setSoTimeout(60000);
            w = new Wire(s);
            w.str(pins.pinFor(ip)); w.str(cmd); w.str(rel);
        }

        void ok() throws IOException {
            w.flush();
            if (w.bool()) return;
            String m = w.str();
            throw m.equals(BAD_PIN) ? new PinException() : new RefusedException(m);
        }

        public void close() { try { s.close(); } catch (IOException ignored) { } }
    }

    static String join(String a, String b) { return a.isEmpty() ? b : a + "\\" + b; }

    static String nameOf(String rel) {
        int i = rel.lastIndexOf('\\');
        return i < 0 ? rel : rel.substring(i + 1);
    }

    static List<Entry> list(String ip, String rel) throws IOException {
        try (Conn c = new Conn(ip, "LIST", rel, null)) {
            c.ok();
            int n = c.w.i32();
            List<Entry> res = new ArrayList<>();
            for (int i = 0; i < n; i++) res.add(new Entry(c.w.str(), c.w.bool(), c.w.i64()));
            return res;
        }
    }

    static long free(String ip, String dir) throws IOException {
        try (Conn c = new Conn(ip, "FREE", dir.isEmpty() ? "*" : dir, null)) {
            c.w.flush();
            if (c.w.bool()) return c.w.i64();
            if (c.w.str().equals(BAD_PIN)) throw new PinException();
            return -1;
        }
    }

    /** Asks the receiver to accept the files. Returns normally if accepted. */
    static void offer(String ip, String dir, int count, long total, List<String> names, Cancel cancel) throws IOException {
        try (Conn c = new Conn(ip, "OFFER", dir.isEmpty() ? "*" : dir, cancel)) {
            c.w.i32(count); c.w.i64(total);
            c.w.str(String.join("\n", names.subList(0, Math.min(3, names.size()))));
            c.w.flush();
            c.s.setSoTimeout(150000);
            boolean accepted = true; String msg = null;
            try { if (c.w.bool()) accepted = c.w.bool(); else msg = c.w.str(); }
            catch (IOException e) { if (cancel != null && cancel.canceled) throw new Canceled(); return; }
            if (BAD_PIN.equals(msg)) throw new PinException();
            if (msg != null) throw new IOException(msg);
            if (!accepted) throw new IOException(L.t("The recipient declined the files", "Получатель отклонил файлы"));
        }
    }

    static void sendFile(String ip, InputStream src, long len, String rel, long modified, Progress p, Cancel cancel) throws IOException {
        try { send(ip, src, len, rel, modified, true, p, cancel); }
        catch (RefusedException e) {
            if (!isUnknown(e)) throw e;
            send(ip, src, len, rel, modified, false, p, cancel); // refused before the first byte of the file was read
        }
        if (cancel != null) cancel.done += len;
    }

    private static void send(String ip, InputStream src, long len, String rel, long modified, boolean dates, Progress p, Cancel cancel) throws IOException {
        try (Conn c = new Conn(ip, dates ? "PUT3|" + len + "|" + ticks(modified) : "PUT", rel, cancel)) {
            if (!dates) c.w.i64(len);
            c.s.setSoTimeout(150000); // the recipient may be answering two questions
            c.ok();
            if (dates && c.w.bool()) { c.w.out.write(0); c.w.flush(); } // the file exists: keep both
            c.s.setSoTimeout(60000);
            try { copy(src, c.w.out, len, nameOf(rel), p, cancel); c.w.flush(); }
            catch (IOException e) {
                if (cancel != null && cancel.canceled) throw new Canceled();
                throw new IOException(L.t("The transfer was interrupted: the recipient canceled it or went offline", "Передача прервана: получатель отменил её или отключился"));
            }
            c.ok();
        }
    }

    static File download(String ip, String rel, boolean dir, File localDir, Progress p, Cancel cancel) throws IOException {
        String name = nameOf(rel);
        checkName(name);
        if (dir) {
            List<Entry> items;
            try { items = list(ip, rel); }
            catch (RefusedException e) { if (!skip(cancel, rel, e)) throw e; cancel.no++; return new File(localDir, name); }
            File d = unique(new File(localDir, name));
            if (!d.mkdirs() && !d.isDirectory()) throw new IOException(L.t("Cannot create folder ", "Не удалось создать папку ") + d);
            for (Entry e : items) download(ip, join(rel, e.name), e.dir, d, p, cancel);
            return d;
        }
        if (cancel != null) cancel.no++;
        try {
            try { return get(ip, rel, localDir, true, p, cancel); }
            catch (RefusedException e) { if (!isUnknown(e)) throw e; return get(ip, rel, localDir, false, p, cancel); }
        } catch (RefusedException e) { if (!skip(cancel, rel, e)) throw e; return new File(localDir, name); }
    }

    /** Inside a folder one unreadable file must not stop the rest. */
    private static boolean skip(Cancel t, String rel, RefusedException e) {
        if (t == null || t.files < 2) return false;
        t.skipped.add(rel + ": " + e.getMessage());
        return true;
    }

    private static File get(String ip, String rel, File localDir, boolean dates, Progress p, Cancel cancel) throws IOException {
        try (Conn c = new Conn(ip, dates ? "GET2" : "GET", rel, cancel)) {
            c.ok();
            long len = c.w.i64(), modified = dates ? millis(c.w.i64()) : 0;
            File f;
            try { f = receive(c.w.in, len, new File(localDir, nameOf(rel)), p, cancel, false, modified); }
            catch (IOException e) { if (cancel != null && cancel.canceled) throw new Canceled(); throw e; }
            if (cancel != null) cancel.done += len;
            return f;
        }
    }

    /** Counts files and bytes of a folder for the common progress. */
    static void measure(String ip, String rel, Cancel t) throws IOException {
        List<Entry> items;
        try { items = list(ip, rel); } catch (RefusedException e) { t.files++; return; } // counts as one item, download reports it
        for (Entry e : items) {
            if (t.canceled) throw new Canceled();
            if (e.dir) measure(ip, join(rel, e.name), t);
            else { t.files++; t.bytes += e.size; }
        }
    }

    static void makeDir(String ip, String rel) throws IOException {
        try (Conn c = new Conn(ip, "MKD", rel, null)) { c.ok(); }
    }

    static void delete(String ip, String rel) throws IOException {
        try (Conn c = new Conn(ip, "DEL", rel, null)) { c.ok(); }
    }

    static void rename(String ip, String rel, String newName) throws IOException {
        try (Conn c = new Conn(ip, "REN", rel, null)) { c.w.str(newName); c.ok(); }
    }

    static void checkName(String n) throws IOException {
        if (n == null || n.trim().isEmpty() || n.equals(".") || n.equals("..") || n.matches(".*[\\\\/:*?\"<>|\\x00-\\x1F].*"))
            throw new IOException(L.t("Invalid name: ", "Недопустимое имя: ") + n);
    }

    static void copy(InputStream src, OutputStream dst, long n, String name, Progress p, Cancel cancel) throws IOException {
        byte[] buf = new byte[1 << 16];
        long done = 0, reported = 0;
        if (p != null) p.on(name, 0, n);
        while (done < n) {
            if (cancel != null && cancel.canceled) throw new Canceled();
            int k = src.read(buf, 0, (int) Math.min(buf.length, n - done));
            if (k <= 0) throw new EOFException(L.t("Connection lost", "Соединение оборвалось"));
            dst.write(buf, 0, k);
            done += k;
            if (p != null && done - reported >= (1 << 20)) { p.on(name, done, n); reported = done; }
        }
        if (p != null) p.on(name, n, n);
    }

    static final Object receiving = new Object();

    static File unique(File f) {
        if (!f.exists() && !new File(f.getPath() + ".part").exists()) return f;
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n, ext = dot > 0 ? n.substring(dot) : "";
        for (int i = 1; ; i++) {
            File c = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!c.exists() && !new File(c.getPath() + ".part").exists()) return c;
        }
    }

    /** Writes n bytes to a .part file, then renames it to a free name next to target. */
    static File receive(InputStream src, long n, File target, Progress p, Cancel cancel, boolean replace, long modified) throws IOException {
        File part;
        synchronized (receiving) {
            if (!(replace && target.isFile() && !new File(target.getPath() + ".part").exists())) target = unique(target);
            part = new File(target.getPath() + ".part");
            new FileOutputStream(part).close();
        }
        try {
            try (OutputStream f = new BufferedOutputStream(new FileOutputStream(part), 1 << 16)) { copy(src, f, n, target.getName(), p, cancel); }
            if (modified > 0) part.setLastModified(modified);
            synchronized (receiving) {
                if (replace && target.isFile()) java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); // old file stays if the move fails
                else {
                    if (target.exists()) target = unique(target);
                    if (!part.renameTo(target)) throw new IOException(L.t("Cannot save ", "Не удалось сохранить ") + target.getName());
                }
            }
            return target;
        } catch (IOException e) {
            part.delete();
            throw e;
        }
    }
}
