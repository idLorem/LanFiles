package lanfiles;

import java.io.*;
import java.net.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;

/** Answers requests from other computers. One shared folder. */
final class Server {
    interface Host {
        String pin();
        boolean confirm();
        /** Starred computers send without asking. */
        boolean trusted(String from);
        /** Shows "X wants to send you files" and completes with the answer. */
        CompletableFuture<Boolean> ask(String from, String what);
        void progress(String from, String name, long done, long total);
        void received(String from, File f);
        /** A file is being sent or received right now. */
        default void active(boolean on) { }
    }

    static final int MAX_FAILS = 5;
    final File root;
    final Host host;
    final Map<String, Integer> fails = new HashMap<>();
    final Map<String, Long> blocked = new HashMap<>(), allowed = new HashMap<>();
    final Map<String, CompletableFuture<Boolean>> asking = new HashMap<>();
    final ExecutorService pool = Executors.newCachedThreadPool();
    ServerSocket listener;

    Server(File root, Host host) { this.root = root; this.host = host; }

    void start(int port) throws IOException {
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(port));
        Thread t = new Thread(() -> {
            while (!listener.isClosed()) {
                try { Socket c = listener.accept(); pool.execute(() -> handle(c)); }
                catch (IOException ignored) { }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    void stop() { try { listener.close(); } catch (IOException ignored) { } }

    void touch(String from) { synchronized (allowed) { if (allowed.containsKey(from)) allowed.put(from, System.currentTimeMillis() + 60000); } }

    static String declined() { return L.t("The recipient declined the files", "Получатель отклонил файлы"); }

    boolean gate(String from, String what, int waitSeconds) {
        if (!host.confirm() || host.trusted(from)) return true;
        CompletableFuture<Boolean> f;
        synchronized (allowed) {
            Long until = allowed.get(from);
            if (until != null && until > System.currentTimeMillis()) { allowed.put(from, System.currentTimeMillis() + 60000); return true; }
            f = asking.get(from);
            if (f == null || f.isDone()) asking.put(from, f = host.ask(from, what));
        }
        boolean ok;
        try { ok = f.get(waitSeconds, TimeUnit.SECONDS); } catch (Exception e) { ok = false; }
        synchronized (allowed) {
            if (asking.get(from) == f && f.isDone()) asking.remove(from);
            if (ok) allowed.put(from, System.currentTimeMillis() + 60000);
        }
        return ok;
    }

    File resolve(String rel) throws IOException {
        if (rel.equals("*") || rel.startsWith("*\\")) rel = rel.length() > 1 ? rel.substring(2) : "";
        String base = root.getCanonicalPath();
        File f = new File(root, rel.replace('\\', '/')).getCanonicalFile();
        if (!f.getPath().equals(base) && !f.getPath().startsWith(base + File.separator))
            throw new IOException(L.t("Path is outside the shared folder", "Путь вне общей папки"));
        return f;
    }

    boolean isRoot(File f) throws IOException { return f.getPath().equals(root.getCanonicalPath()); }

    static void deleteAll(File f) throws IOException {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteAll(k);
        if (!f.delete()) throw new IOException(L.t("Cannot delete ", "Не удалось удалить ") + f.getName());
    }

    void handle(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(60000);
            Wire w = new Wire(s);
            try {
                String pin = w.str(), cmd = w.str(), rel = w.str();
                long len = cmd.equals("PUT") || cmd.equals("PUT2") ? w.i64() : 0;
                long modified = 0;
                if (cmd.startsWith("PUT3|")) { // PUT2 plus the file's date; size and date are inside the command, so an older version leaves nothing unread
                    String[] a = cmd.split("\\|");
                    len = Long.parseLong(a[1]); modified = Net.millis(Long.parseLong(a[2])); cmd = "PUT2";
                }
                String newName = cmd.equals("REN") ? w.str() : null;
                int offerCount = 0; long offerSize = 0; String offerNames = null;
                if (cmd.equals("OFFER")) { offerCount = w.i32(); offerSize = w.i64(); offerNames = w.str(); }
                String from = s.getInetAddress().getHostAddress();
                synchronized (fails) {
                    Long until = blocked.get(from);
                    if (until != null) {
                        if (until > System.currentTimeMillis()) throw new IOException(L.t("Too many wrong passwords. Try again in 10 minutes", "Слишком много неверных паролей. Попробуйте через 10 минут"));
                        blocked.remove(from);
                    }
                }
                if (host.pin().isEmpty()) throw new IOException(L.t("Set a password in LanFiles on the phone", "Задайте пароль в LanFiles на телефоне"));
                if (!pin.equals(host.pin())) {
                    synchronized (fails) { // count before the pause, so parallel guesses hit the limit too
                        int n = fails.getOrDefault(from, 0) + 1;
                        if (n >= MAX_FAILS) { fails.remove(from); blocked.put(from, System.currentTimeMillis() + 600000); }
                        else fails.put(from, n);
                    }
                    Thread.sleep(1000);
                    throw new IOException(Net.BAD_PIN);
                }
                boolean late;
                synchronized (fails) {
                    Long until = blocked.get(from); // blocked by a parallel wrong guess: answer like a wrong password, so the right one is not revealed
                    late = until != null && until > System.currentTimeMillis();
                    if (!late) fails.remove(from);
                }
                if (late) { Thread.sleep(1000); throw new IOException(Net.BAD_PIN); }
                if (cmd.equals("OFFER")) {
                    StringBuilder names = new StringBuilder();
                    int shown = 0;
                    for (String n : offerNames.split("\n")) {
                        n = L.cleanName(n);
                        if (n.isEmpty() || shown == 3) continue;
                        if (shown++ > 0) names.append(", ");
                        names.append(n);
                    }
                    if (offerCount > 3) names.append(", …");
                    String what = L.t("Items: ", "Объектов: ") + offerCount + ", " + L.size(offerSize) + "\n" + names;
                    boolean ok = gate(from, what, 120);
                    w.bool(true); w.bool(ok); w.flush();
                    return;
                }
                File p = resolve(rel);
                switch (cmd) {
                    case "LIST2":
                    case "LIST": {
                        boolean dates = cmd.equals("LIST2");
                        File[] all = p.listFiles();
                        if (all == null) throw new FileNotFoundException(L.t("Not found: ", "Не найдено: ") + rel);
                        int n = 0;
                        for (File f : all) if (f.isDirectory() || !f.getName().endsWith(".part")) n++;
                        w.bool(true); w.i32(n);
                        for (File f : all) if (f.isDirectory()) { w.str(f.getName()); w.bool(true); w.i64(0); if (dates) w.i64(Net.ticks(f.lastModified())); }
                        for (File f : all) if (!f.isDirectory() && !f.getName().endsWith(".part")) { w.str(f.getName()); w.bool(false); w.i64(f.length()); if (dates) w.i64(Net.ticks(f.lastModified())); }
                        break;
                    }
                    case "MKD":
                        if (!gate(from, p.getName(), 50)) throw new IOException(declined());
                        if (!p.mkdirs() && !p.isDirectory()) throw new IOException(L.t("Cannot create folder ", "Не удалось создать папку ") + p.getName());
                        w.bool(true);
                        break;
                    case "FREE":
                        w.bool(true); w.i64(root.getUsableSpace());
                        break;
                    case "GET":
                    case "GET2":
                        host.active(true);
                        try (InputStream f = new FileInputStream(p)) {
                            long n = p.length();
                            w.bool(true); w.i64(n); if (cmd.equals("GET2")) w.i64(Net.ticks(p.lastModified())); w.flush();
                            Net.copy(f, w.out, n, p.getName(), null, null);
                        } finally { host.active(false); }
                        break;
                    case "PUT":
                    case "PUT2": {
                        if (isRoot(p)) throw new IOException(L.t("Empty file name", "Пустое имя файла"));
                        Net.checkName(p.getName());
                        if (root.getUsableSpace() < len) throw new IOException(L.t("Not enough disk space", "Недостаточно места на диске"));
                        if (!gate(from, p.getName() + ", " + L.size(len), 50)) throw new IOException(declined());
                        File dir = p.getParentFile();
                        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException(L.t("Cannot create folder ", "Не удалось создать папку ") + dir.getName());
                        boolean replace = false;
                        if (cmd.equals("PUT2")) { // the sender decides about an existing file: 0 keep both, 1 replace, 2 skip
                            boolean exists = p.isFile();
                            w.bool(true); w.bool(exists); w.flush();
                            if (exists) {
                                s.setSoTimeout(600000);
                                int d = w.in.read();
                                s.setSoTimeout(60000);
                                if (d == 2) { touch(from); w.bool(true); w.flush(); break; }
                                replace = d == 1;
                            }
                        } else { w.bool(true); w.flush(); }
                        File saved;
                        host.active(true);
                        try { saved = Net.receive(w.in, len, p, (name, done, total) -> host.progress(from, name, done, total), null, replace, modified); }
                        finally { host.active(false); }
                        touch(from);
                        w.bool(true);
                        host.received(from, saved);
                        break;
                    }
                    case "DEL":
                        if (isRoot(p)) throw new IOException(L.t("The shared folder cannot be deleted", "Нельзя удалить общую папку"));
                        if (!p.exists()) throw new FileNotFoundException(L.t("Not found: ", "Не найдено: ") + rel);
                        deleteAll(p);
                        w.bool(true);
                        break;
                    case "REN": {
                        Net.checkName(newName);
                        if (isRoot(p)) throw new IOException(L.t("The shared folder cannot be renamed", "Нельзя переименовать общую папку"));
                        File target = new File(p.getParentFile(), newName);
                        boolean caseOnly = target.getName().equalsIgnoreCase(p.getName());
                        if (!caseOnly && target.exists()) throw new IOException(L.t("This name already exists", "Такое имя уже есть"));
                        if (!p.renameTo(target)) throw new IOException(L.t("Cannot rename ", "Не удалось переименовать ") + p.getName());
                        w.bool(true);
                        break;
                    }
                    default:
                        throw new IOException(L.t("Unknown command", "Неизвестная команда"));
                }
                w.flush();
            } catch (Exception e) {
                try { w.bool(false); w.str(e.getMessage() == null ? e.toString() : e.getMessage()); w.flush(); } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }
}
