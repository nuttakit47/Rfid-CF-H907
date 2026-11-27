package com.gmr.rfidh907;

import android.app.Activity;
import android.content.ContentValues;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.cf.serial.CfSerial;
import com.cf.zsdk.cmd.CmdBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Step 1 of the CF-H907 app: find out how the built-in UHF module is reached.
 *  - lists UHF/RFID apps (and exports their APK - the vendor demo carries the real SDK)
 *  - lists serial ports and probes them with both Chafon protocols at common bauds
 *  - looks for UHF power-control nodes in /sys and /proc
 *  - saves a report to Download/ to send back
 */
public class MainActivity extends Activity {
    private TextView log;
    private ScrollView scroll;
    private final StringBuilder report = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean busy = false;

    private static final int[] BAUDS = {115200, 57600, 38400, 9600, 230400, 460800, 921600};
    private static final Pattern PORT = Pattern.compile("tty(S|HS|MT|MSM|USB|GS|AMA|HSL|SAC|ACM)\\d+");
    private static final Pattern UHF_NAME = Pattern.compile("(?i).*(uhf|rfid|chafon|r2000|e710|pr9200).*");
    private static final Pattern UHF_APP = Pattern.compile("(?i).*(uhf|rfid|chafon|inventory|reader|com\\.cf\\.).*");

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(16, 16, 16, 16);

        LinearLayout row1 = new LinearLayout(this);
        LinearLayout row2 = new LinearLayout(this);
        row1.addView(button("1. Apps + export APK", this::scanApps));
        row1.addView(button("2. Probe ports", () -> probePorts(false)));
        row2.addView(button("3. Power on + probe", () -> probePorts(true)));
        row2.addView(button("Save report", this::saveReport));
        root.addView(row1);
        root.addView(row2);

        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE", "android.permission.READ_EXTERNAL_STORAGE"}, 1);
        }
        say("H907 Probe 0.1  |  " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")  Android " + Build.VERSION.RELEASE);
        say("Close the vendor RFID app first (it may hold the serial port).");
        say("Press 1, then 2, then 3, then Save report.\n");
    }

    private Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(v -> runBg(action));
        b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private void runBg(Runnable r) {
        if (busy) { say("...busy, wait"); return; }
        busy = true;
        new Thread(() -> {
            try { r.run(); } catch (Throwable t) { say("ERROR: " + t); } finally { busy = false; say("--- done ---\n"); }
        }).start();
    }

    private void say(String s) {
        synchronized (report) { report.append(s).append('\n'); }
        ui.post(() -> {
            log.append(s + "\n");
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    // ---------------------------------------------------------------- apps --
    private void scanApps() {
        say("== UHF/RFID apps ==");
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        int n = 0;
        for (ApplicationInfo ai : apps) {
            String label = String.valueOf(pm.getApplicationLabel(ai));
            if (ai.packageName.equals(getPackageName())) continue;
            if (!UHF_APP.matcher(ai.packageName).matches() && !UHF_APP.matcher(label).matches()) continue;
            n++;
            File apk = new File(ai.sourceDir);
            say(label + "  [" + ai.packageName + "]  " + ai.sourceDir + "  " + apk.length() / 1024 + " KB");
            String out = copyToDownloads(apk, "uhfapp_" + ai.packageName + ".apk", "application/vnd.android.package-archive");
            say("   export -> " + out);
        }
        if (n == 0) say("(no app name matched uhf/rfid/chafon/inventory/reader)");
    }

    // --------------------------------------------------------------- ports --
    private List<File> listPorts() {
        List<File> ports = new ArrayList<>();
        File[] dev = new File("/dev").listFiles();
        if (dev != null) for (File f : dev) if (PORT.matcher(f.getName()).matches()) ports.add(f);
        return ports;
    }

    private void probePorts(boolean powerOn) {
        if (powerOn) powerOnNodes(); else listPowerNodes();
        say("== Serial ports ==");
        List<File> ports = listPorts();
        List<File> usable = new ArrayList<>();
        for (File p : ports) {
            boolean rw = p.canRead() && p.canWrite();
            say(String.format(Locale.US, "%-16s %s", p.getPath(), rw ? "read/write OK" : "no permission"));
            if (rw) usable.add(p);
        }
        if (usable.isEmpty()) { say("No serial port this app may open."); return; }
        say("\n== Probing (old = UHFReader288 'reader info', new = CF SDK 'device info') ==");
        byte[] oldCmd = oldFrame(0x21, new byte[0]);
        byte[] newCmd = CmdBuilder.buildGetDeviceInfoCmd();
        say("old cmd: " + hex(oldCmd, oldCmd.length));
        say("new cmd: " + hex(newCmd, newCmd.length));
        int hits = 0;
        for (File p : usable) {
            for (int baud : BAUDS) {
                CfSerial s = null;
                try {
                    s = new CfSerial(p.getPath(), baud, 0);
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    drain(in);
                    out.write(oldCmd); out.flush();
                    byte[] r1 = readFor(in, 400);
                    drain(in);
                    out.write(newCmd); out.flush();
                    byte[] r2 = readFor(in, 400);
                    boolean oldOk = r1.length >= 5 && (r1[2] & 0xFF) == 0x21;
                    String line = String.format(Locale.US, "%s @%d  old:%s  new:%s", p.getName(), baud,
                            r1.length == 0 ? "-" : hex(r1, Math.min(r1.length, 24)) + (oldOk ? "  <== OLD PROTOCOL" : ""),
                            r2.length == 0 ? "-" : hex(r2, Math.min(r2.length, 24)) + "  <== NEW PROTOCOL?");
                    if (r1.length > 0 || r2.length > 0) { hits++; say("*** " + line); }
                } catch (Throwable t) {
                    say(p.getName() + " @" + baud + "  open failed: " + t.getMessage());
                    break;
                } finally {
                    if (s != null) try { s.closeSerial(); } catch (Throwable ignored) {}
                }
            }
        }
        say(hits == 0 ? "\nNo answer on any port. Try 3 (power on), or start an inventory in the vendor app, close it, and probe again."
                      : "\n" + hits + " port/baud answered (lines with ***).");
    }

    private static byte[] readFor(InputStream in, int ms) throws Exception {
        byte[] buf = new byte[512];
        int n = 0;
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end && n < buf.length) {
            int avail = in.available();
            if (avail > 0) n += in.read(buf, n, Math.min(avail, buf.length - n));
            else Thread.sleep(10);
        }
        byte[] out = new byte[n];
        System.arraycopy(buf, 0, out, 0, n);
        return out;
    }

    private static void drain(InputStream in) throws Exception {
        Thread.sleep(30);
        while (in.available() > 0) in.read(new byte[in.available()]);
    }

    // UHFReader288 frame: Len Adr Cmd Data CRC16(LSB first, poly 0x8408, init 0xFFFF)
    private static byte[] oldFrame(int cmd, byte[] data) {
        byte[] f = new byte[5 + data.length];
        f[0] = (byte) (4 + data.length);
        f[1] = (byte) 0xFF;
        f[2] = (byte) cmd;
        System.arraycopy(data, 0, f, 3, data.length);
        int crc = 0xFFFF;
        for (int i = 0; i < 3 + data.length; i++) {
            crc ^= f[i] & 0xFF;
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? (crc >> 1) ^ 0x8408 : crc >> 1;
        }
        f[3 + data.length] = (byte) (crc & 0xFF);
        f[4 + data.length] = (byte) ((crc >> 8) & 0xFF);
        return f;
    }

    // --------------------------------------------------------- power nodes --
    private List<File> findNodes() {
        List<File> found = new ArrayList<>();
        String[] roots = {"/sys/class", "/proc", "/sys/devices/platform", "/sys/bus/platform/drivers", "/dev"};
        for (String r : roots) walk(new File(r), 0, found);
        String[] known = {"/proc/gpiocontrol", "/sys/class/misc/mtgpio/pin", "/proc/driver/gpio", "/sys/class/gpio"};
        for (String k : known) { File f = new File(k); if (f.exists() && !found.contains(f)) found.add(f); }
        return found;
    }

    private void walk(File dir, int depth, List<File> out) {
        if (depth > 3 || out.size() > 200) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name.matches("\\d+") && dir.getPath().equals("/proc")) continue;  // skip process dirs
            if (UHF_NAME.matcher(name).matches()) out.add(f);
            if (f.isDirectory() && !isLink(f)) walk(f, depth + 1, out);
        }
    }

    private static boolean isLink(File f) {
        try { return !f.getCanonicalPath().equals(f.getAbsolutePath()); } catch (Exception e) { return true; }
    }

    private void listPowerNodes() {
        say("== UHF-related nodes in /sys /proc /dev ==");
        List<File> nodes = findNodes();
        if (nodes.isEmpty()) say("(none found)");
        for (File f : nodes) {
            String v = "";
            if (f.isFile() && f.canRead() && f.length() < 4096) v = "  = " + readSmall(f);
            say((f.isDirectory() ? "[dir] " : "      ") + f.getPath() + (f.canWrite() ? "  (writable)" : "") + v);
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) say("        " + k.getName() + (k.canWrite() ? "  (writable)" : "") + (k.isFile() && k.canRead() ? "  = " + readSmall(k) : ""));
            }
        }
        say("");
    }

    private void powerOnNodes() {
        listPowerNodes();
        say("== Trying power-on (writes '1' to writable UHF power/enable nodes) ==");
        int n = 0;
        for (File f : findNodes()) {
            List<File> cands = new ArrayList<>();
            if (f.isFile()) cands.add(f);
            else { File[] k = f.listFiles(); if (k != null) for (File x : k) if (x.isFile()) cands.add(x); }
            for (File c : cands) {
                String nm = c.getName().toLowerCase(Locale.US);
                if (!c.canWrite()) continue;
                if (!(nm.contains("power") || nm.contains("enable") || nm.equals("en") || nm.contains("pwr") || nm.contains("uhf") || nm.contains("rfid") || nm.equals("value"))) continue;
                try (FileOutputStream o = new FileOutputStream(c)) {
                    o.write("1".getBytes());
                    n++;
                    say("wrote 1 -> " + c.getPath());
                } catch (Throwable t) { say("write failed " + c.getPath() + ": " + t.getMessage()); }
            }
        }
        if (n == 0) say("(no writable power node)");
        try { Thread.sleep(800); } catch (InterruptedException ignored) {}
        say("");
    }

    private static String readSmall(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[200];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n).trim().replace('\n', ' ');
        } catch (Throwable t) { return "(unreadable)"; }
    }

    // -------------------------------------------------------------- output --
    private void saveReport() {
        String text;
        synchronized (report) { text = report.toString(); }
        File tmp = new File(getCacheDir(), "rfid_probe_report.txt");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(text.getBytes("UTF-8")); }
        catch (Throwable t) { say("report write failed: " + t); return; }
        say("report -> " + copyToDownloads(tmp, "rfid_probe_report.txt", "text/plain"));
    }

    /** Copies a file into the public Download folder; returns where it went or the error. */
    private String copyToDownloads(File src, String name, String mime) {
        try (InputStream in = new FileInputStream(src)) {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return "failed (MediaStore)";
                try (OutputStream out = getContentResolver().openOutputStream(uri)) { copy(in, out); }
                return "Download/" + name;
            }
            File dst = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name);
            try (OutputStream out = new FileOutputStream(dst)) { copy(in, out); }
            return dst.getPath();
        } catch (Throwable t) {
            return "failed: " + t.getMessage();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    private static String hex(byte[] b, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(String.format("%02X ", b[i] & 0xFF));
        return s.toString().trim();
    }
}
