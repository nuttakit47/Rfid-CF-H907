package com.gmr.rfidh907;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * RFID tool for the CF-H907: scan (labels as text), verify against an
 * Excel list, write pairs from a list, reset tags. Same rules as the Pi web app.
 */
public class MainActivity extends Activity {
    // ------------------------------------------------------------ state --
    enum Mode { IDLE, SCAN, VERIFY, WRITE, RESET }
    private volatile Mode mode = Mode.IDLE;
    private volatile boolean loopRunning = false;

    private final Uhf uhf = new Uhf();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private SharedPreferences prefs;
    private ToneGenerator tone;

    private int readPower = 30, writePower = 10;

    // scan
    private static final class Seen { int reads; int rssi; long last; }
    private final LinkedHashMap<String, Seen> scanTags = new LinkedHashMap<>();
    // verify
    private List<String> vList = new ArrayList<>();
    private int vExpected = 2;
    private final LinkedHashMap<String, Long> vSeen = new LinkedHashMap<>();  // epc -> last seen ms
    private String vFilter = "all";
    private boolean vFollow = true;
    private final Set<String> vBeeped = new HashSet<>();
    // write
    private static final class Item { String v; List<String> done = new ArrayList<>(); List<String> hex = new ArrayList<>(); }
    private List<Item> wList = new ArrayList<>();
    private int wIdx = 0, wCopies = 2;
    private boolean wNoDash = false;
    private volatile boolean wWaitRemoval = false;
    private String wPrevNorm = "";
    private volatile String wMsg = "";
    private volatile int wMsgColor = Color.DKGRAY;
    // single write
    private boolean wSingle = false;
    private List<Uhf.Tag> sFound = new ArrayList<>();
    private String sSel = null;
    private String sLastValue = "";
    private volatile String sMsg = "";
    private volatile int sMsgColor = Color.DKGRAY;
    private volatile boolean sBusy = false;
    // scan rows -> epcs (for tap/long-press)
    private List<List<String>> scanRowEpcs = new ArrayList<>();
    // reset
    private final Set<String> rDone = new HashSet<>();
    private int rCount = 0;
    private boolean rTextOnly = true;
    private volatile String rMsg = "";
    private final List<String> rLog = new ArrayList<>();

    // -------------------------------------------------------------- views --
    private TextView status;
    private final List<Button> tabButtons = new ArrayList<>();
    private final List<View> panels = new ArrayList<>();
    private int tab = 0;

    private Button scanBtn, verifyBtn, writeBtn, resetBtn;
    private TextView scanInfo, vLatest, vSummary, wValue, wCopyInfo, wProgress, wMsgView, rCountView, rMsgView, setupInfo;
    private LinearLayout vFilters;
    private RowAdapter scanAdapter, vAdapter, wAdapter, rAdapter;
    private ListView vListView, wListView;
    private EditText vExpectedEdit, wCopiesEdit, wPowerEdit, rPowerEdit, readPowerEdit, writePowerEdit;
    private CheckBox wNoDashBox, rTextOnlyBox, vFollowBox, sHexBox;
    private Button wModeSingle, wModeBatch, sWriteBtn;
    private View wBatchPanel, wSinglePanel;
    private EditText sValueEdit, sCopyEdit;
    private TextView sSelView, sMsgView;
    private RowAdapter sAdapter;

    private static final int REQ_VERIFY = 11, REQ_WRITE = 12;
    private static final int GREEN = 0xFF16A34A, ORANGE = 0xFFD97706, GRAY = 0xFF6B7280, RED = 0xFFDC2626, PURPLE = 0xFF8B5CF6, BLUE = 0xFF2563EB;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("rfid", MODE_PRIVATE);
        try { tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 90); } catch (Throwable ignored) {}
        loadState();
        wSingle = prefs.getBoolean("wSingle", false);
        buildUi();
        showTab(prefs.getInt("tab", 0));
        status("กำลังเปิดโมดูล UHF...", GRAY);
        worker.submit(() -> {
            boolean ok = uhf.open();
            ui.post(() -> {
                status(ok ? "พร้อม · " + uhf.info : "เปิดโมดูลไม่ได้: " + uhf.error, ok ? GREEN : RED);
                setupInfo.setText(infoText());
            });
        });
        ui.postDelayed(renderTick, 400);
        if (Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction("android.rfid.FUN_KEY");
        f.addAction("android.intent.action.FUN_KEY");
        registerReceiver(keyReceiver, f);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(keyReceiver); } catch (Throwable ignored) {}
        stopMode();
        saveState();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mode = Mode.IDLE;
        worker.submit(uhf::close);
        worker.shutdown();
        if (tone != null) tone.release();
    }

    // side trigger: the vendor ROM broadcasts it; keyup of 133/134/137 = toggle
    private final BroadcastReceiver keyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int code = i.getIntExtra("keyCode", 0);
            if (code == 0) code = i.getIntExtra("keycode", 0);
            if (!i.getBooleanExtra("keydown", false) && (code == 133 || code == 134 || code == 137)) toggleCurrent();
        }
    };

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == 133 || keyCode == 134 || keyCode == 137 || keyCode == 280 || keyCode == 293) { toggleCurrent(); return true; }
        return super.onKeyUp(keyCode, event);
    }

    private void toggleCurrent() {
        Mode want = tab == 0 ? Mode.SCAN : tab == 1 ? Mode.VERIFY : tab == 2 ? Mode.WRITE : tab == 3 ? Mode.RESET : Mode.IDLE;
        if (want == Mode.IDLE) return;
        if (want == Mode.WRITE && wSingle) { findTags(); return; }
        if (mode == want) stopMode(); else startMode(want);
    }

    // ------------------------------------------------------------- worker --
    private void startMode(Mode m) {
        if (m == Mode.VERIFY && vList.isEmpty()) { toast("โหลดรายการก่อน"); return; }
        if (m == Mode.WRITE) {
            if (wList.isEmpty()) { toast("โหลดรายการก่อน"); return; }
            readEdits();
            synchronized (lock) {
                int next = nextIdx(wIdx);
                if (next < 0) next = nextIdx(0);
                if (next < 0) { toast("เขียนครบทุกค่าแล้ว"); return; }
                wIdx = next;
            }
            wWaitRemoval = false;
        }
        if (m == Mode.RESET) readEdits();
        mode = m;
        beep(ToneGenerator.TONE_PROP_BEEP, 60);
        if (!loopRunning) { loopRunning = true; worker.submit(this::loop); }
        render();
    }

    private void stopMode() {
        mode = Mode.IDLE;
        saveState();
        render();
    }

    private void loop() {
        try {
            if (!uhf.open()) { status("เปิดโมดูลไม่ได้: " + uhf.error, RED); mode = Mode.IDLE; return; }
            while (mode != Mode.IDLE) {
                switch (mode) {
                    case SCAN:
                    case VERIFY: readStep(); break;
                    case WRITE: writeStep(); break;
                    case RESET: resetStep(); break;
                    default: break;
                }
            }
        } catch (Throwable t) {
            status("ผิดพลาด: " + t, RED);
            mode = Mode.IDLE;
        } finally {
            loopRunning = false;
            ui.post(this::render);
        }
    }

    private void readStep() {
        uhf.power(readPower, readPower);
        Map<String, Uhf.Tag> tags = uhf.inventory(150);
        long now = System.currentTimeMillis();
        synchronized (lock) {
            for (Uhf.Tag t : tags.values()) {
                if (mode == Mode.SCAN) {
                    Seen s = scanTags.get(t.epc);
                    if (s == null) { s = new Seen(); scanTags.put(t.epc, s); }
                    s.reads += t.reads; s.rssi = t.rssi; s.last = now;
                } else {
                    vSeen.remove(t.epc);       // re-insert = most recent last
                    vSeen.put(t.epc, now);
                }
            }
        }
        if (tags.isEmpty()) sleep(30);
    }

    private int nextIdx(int from) {
        for (int i = Math.max(0, from); i < wList.size(); i++) if (wList.get(i).done.size() < wCopies) return i;
        return -1;
    }

    private void writeStep() {
        uhf.power(writePower, writePower);
        Map<String, Uhf.Tag> seen = uhf.inventory(200);
        Item cur;
        Set<String> listNorm = new HashSet<>();
        synchronized (lock) {
            if (wIdx >= wList.size()) { mode = Mode.IDLE; return; }
            cur = wList.get(wIdx);
            for (Item it : wList) listNorm.add(Txt.norm(it.v));
        }
        if (wWaitRemoval) {
            for (Uhf.Tag t : seen.values()) if (Txt.norm(Txt.text(t.epc)).equals(wPrevNorm)) { wmsg("✓✓ ครบแล้ว - เอาแท็กออก แล้ววางคู่ต่อไป", GREEN); sleep(150); return; }
            wWaitRemoval = false;
        }
        List<Uhf.Tag> blanks = new ArrayList<>();
        for (Uhf.Tag t : seen.values()) {
            String n = Txt.norm(Txt.text(t.epc));
            if (n.isEmpty() || !listNorm.contains(n)) blanks.add(t);
        }
        int need = wCopies - cur.done.size();
        if (blanks.isEmpty()) {
            if (cur.done.isEmpty()) wmsg("วางแท็กเปล่า " + need + " อัน ใกล้หัวอ่าน", Color.DKGRAY);
            else wmsg("✓ " + cur.done.size() + "/" + wCopies + " · รออีก " + need + " แท็ก (อย่าเพิ่งเอาออก)", GREEN);
            sleep(100);
            return;
        }
        if (blanks.size() > need) {
            wmsg("⚠ เจอแท็กเปล่า " + blanks.size() + " อัน - ให้เหลือแค่ " + need + " อัน (ลดกำลังเขียน หรือเอาอันอื่นออกห่าง)", RED);
            beep(ToneGenerator.TONE_PROP_NACK, 150);
            sleep(600);
            return;
        }
        blanks.sort((a, b) -> b.rssi - a.rssi);
        for (Uhf.Tag b : blanks) {
            if (mode != Mode.WRITE) return;
            int copyNo = cur.done.size() + 1;
            String hex = Txt.epcFor(cur.v, copyNo, wNoDash);
            boolean ok = uhf.writeEpc(b.epc, hex);
            if (!ok) {
                // ACK lost? count it only if the new EPC is now there and the old one is gone
                Map<String, Uhf.Tag> after = uhf.inventory(150);
                ok = after.containsKey(hex) && !after.containsKey(b.epc);
            }
            if (ok) {
                synchronized (lock) { cur.done.add(b.epc); cur.hex.add(hex); }
                saveState();
                beep(ToneGenerator.TONE_PROP_BEEP, 70);
                wmsg("✓ เขียนแล้ว " + cur.v + " " + cur.done.size() + "/" + wCopies, GREEN);
            } else {
                beep(ToneGenerator.TONE_PROP_NACK, 150);
                wmsg("เขียนไม่ผ่าน กำลังลองใหม่ (" + uhf.error + ")", RED);
            }
        }
        if (cur.done.size() >= wCopies) {
            int next;
            synchronized (lock) { next = nextIdx(wIdx + 1); }
            wPrevNorm = Txt.norm(cur.v);
            if (next < 0) {
                mode = Mode.IDLE;
                beep(ToneGenerator.TONE_CDMA_CONFIRM, 400);
                wmsg("เขียนครบทุกค่าแล้ว!", GREEN);
            } else {
                synchronized (lock) { wIdx = next; }
                wWaitRemoval = true;
                beep(ToneGenerator.TONE_PROP_BEEP2, 150);
            }
            saveState();
        }
    }

    private void resetStep() {
        uhf.power(writePower, writePower);
        Map<String, Uhf.Tag> seen = uhf.inventory(200);
        List<Uhf.Tag> todo = new ArrayList<>();
        for (Uhf.Tag t : seen.values()) {
            if (rDone.contains(t.epc)) continue;
            if (rTextOnly && Txt.text(t.epc).isEmpty()) continue;
            todo.add(t);
        }
        if (todo.isEmpty()) { rMsg = "รอแท็ก..."; sleep(100); return; }
        for (Uhf.Tag t : todo) {
            if (mode != Mode.RESET) return;
            String fresh = Txt.randomEpc();
            if (uhf.writeEpc(t.epc, fresh)) {
                synchronized (lock) {
                    rDone.add(fresh); rCount++;
                    rLog.add(0, time() + "  " + Txt.label(t.epc) + "  →  " + fresh);
                }
                rMsg = "✓ " + Txt.label(t.epc) + " → " + fresh;
                beep(ToneGenerator.TONE_PROP_BEEP, 60);
            } else {
                rMsg = "รีเซ็ตไม่ผ่าน ลองใหม่ (" + uhf.error + ")";
                beep(ToneGenerator.TONE_PROP_NACK, 150);
            }
        }
    }

    // ---------------------------------------------------------------- UI --
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF3F5F8);

        status = text("", 13, false);
        status.setPadding(dp(10), dp(6), dp(10), dp(6));
        status.setTextColor(Color.WHITE);
        root.addView(status);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        LinearLayout tabs = new LinearLayout(this);
        String[] names = {"สแกน", "ตรวจสอบ", "เขียน", "รีเซ็ต", "ตั้งค่า"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button b = button(names[i], v -> showTab(idx));
            tabButtons.add(b);
            tabs.addView(b);
        }
        hs.addView(tabs);
        root.addView(hs);

        FrameLayout content = new FrameLayout(this);
        panels.add(buildScan());
        panels.add(buildVerify());
        panels.add(buildWrite());
        panels.add(buildReset());
        panels.add(buildSetup());
        for (View p : panels) content.addView(p);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private void showTab(int i) {
        if (i != tab && mode != Mode.IDLE) stopMode();
        tab = Math.max(0, Math.min(4, i));
        for (int k = 0; k < panels.size(); k++) {
            panels.get(k).setVisibility(k == tab ? View.VISIBLE : View.GONE);
            tabButtons.get(k).setBackgroundColor(k == tab ? BLUE : 0xFFE5E7EB);
            tabButtons.get(k).setTextColor(k == tab ? Color.WHITE : Color.BLACK);
        }
        prefs.edit().putInt("tab", tab).apply();
        render();
    }

    private LinearLayout panel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(8), dp(6), dp(8), dp(6));
        return p;
    }

    private View buildScan() {
        LinearLayout p = panel();
        LinearLayout r = row();
        scanBtn = button("เริ่มสแกน", v -> { if (mode == Mode.SCAN) stopMode(); else startMode(Mode.SCAN); });
        r.addView(scanBtn, weight());
        r.addView(button("ล้าง", v -> { synchronized (lock) { scanTags.clear(); } render(); }), weight());
        r.addView(button("คัดลอกทั้งหมด", v -> copyAllScan()), weight());
        r.addView(button("CSV", v -> exportScan()));
        p.addView(r);
        scanInfo = text("", 14, true);
        p.addView(scanInfo);
        scanAdapter = new RowAdapter();
        ListView lv = new ListView(this);
        lv.setAdapter(scanAdapter);
        lv.setOnItemClickListener((parent, view, pos, id) -> copy(((Row) scanAdapter.getItem(pos)).title));
        lv.setOnItemLongClickListener((parent, view, pos, id) -> { scanMenu(pos); return true; });
        p.addView(lv, fill());
        p.addView(text("แตะแถว = คัดลอกข้อความ · กดค้าง = เมนู (คัดลอก EPC / เขียนแท็กนี้) · ปุ่มยิง = เริ่ม/หยุด", 11, false));
        return p;
    }

    private View buildVerify() {
        LinearLayout p = panel();
        LinearLayout r1 = row();
        r1.addView(button("โหลดไฟล์ (xlsx/csv)", v -> pickFile(REQ_VERIFY)), weight());
        r1.addView(button("วางข้อความ", v -> pasteList(REQ_VERIFY)), weight());
        p.addView(r1);
        LinearLayout r2 = row();
        r2.addView(text("ต้องมีกี่แท็กต่อค่า", 13, false));
        vExpectedEdit = number(vExpected);
        r2.addView(vExpectedEdit);
        vFollowBox = new CheckBox(this);
        vFollowBox.setText("เลื่อนตามล่าสุด");
        vFollowBox.setChecked(vFollow);
        vFollowBox.setOnCheckedChangeListener((b, c) -> vFollow = c);
        r2.addView(vFollowBox);
        p.addView(r2);
        LinearLayout r3 = row();
        verifyBtn = button("เริ่มตรวจ", v -> { readEdits(); if (mode == Mode.VERIFY) stopMode(); else startMode(Mode.VERIFY); });
        r3.addView(verifyBtn, weight());
        r3.addView(button("ล้างผล", v -> confirm("ล้างผลที่ตรวจไว้ทั้งหมด?", () -> { synchronized (lock) { vSeen.clear(); vBeeped.clear(); } saveState(); render(); })), weight());
        r3.addView(button("ส่งออก", v -> exportVerify()), weight());
        p.addView(r3);
        vLatest = text("-", 22, true);
        vLatest.setPadding(dp(10), dp(6), dp(10), dp(6));
        vLatest.setBackgroundColor(Color.WHITE);
        p.addView(vLatest);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        vFilters = new LinearLayout(this);
        hs.addView(vFilters);
        p.addView(hs);
        vSummary = text("", 12, false);
        p.addView(vSummary);
        vAdapter = new RowAdapter();
        vListView = new ListView(this);
        vListView.setAdapter(vAdapter);
        vListView.setOnItemClickListener((parent, view, pos, id) -> copy(((Row) vAdapter.getItem(pos)).title));
        p.addView(vListView, fill());
        return p;
    }

    private View buildWrite() {
        LinearLayout outer = panel();
        LinearLayout m = row();
        wModeSingle = button("เขียนเดี่ยว", v -> setWriteMode(true));
        wModeBatch = button("เขียนกลุ่ม (จากรายการ)", v -> setWriteMode(false));
        m.addView(wModeSingle, weight());
        m.addView(wModeBatch, weight());
        outer.addView(m);
        LinearLayout pw = row();
        pw.addView(text("กำลังเขียน", 13, false));
        wPowerEdit = number(writePower);
        pw.addView(wPowerEdit);
        pw.addView(text("dBm", 13, false));
        wNoDashBox = new CheckBox(this);
        wNoDashBox.setText("ตัดขีด -");
        wNoDashBox.setChecked(wNoDash);
        pw.addView(wNoDashBox);
        outer.addView(pw);
        FrameLayout body = new FrameLayout(this);
        wSinglePanel = buildSingle();
        wBatchPanel = buildBatch();
        body.addView(wSinglePanel);
        body.addView(wBatchPanel);
        outer.addView(body, fill());
        return outer;
    }

    private void setWriteMode(boolean single) {
        if (mode == Mode.WRITE) stopMode();
        wSingle = single;
        prefs.edit().putBoolean("wSingle", single).apply();
        render();
    }

    private View buildSingle() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        LinearLayout r1 = row();
        r1.addView(button("สแกนหาแท็ก", v -> findTags()), weight());
        p.addView(r1);
        sSelView = text("ยังไม่ได้เลือกแท็ก", 14, true);
        p.addView(sSelView);
        sValueEdit = new EditText(this);
        sValueEdit.setHint("ข้อความที่จะเขียน เช่น P703-RSB-028");
        sValueEdit.setSingleLine(true);
        sValueEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        sValueEdit.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sValueEdit.setTextSize(20);
        sValueEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(Editable e) {
                // new value -> start again at tag 1 of its pair
                if (sCopyEdit != null && !e.toString().trim().equals(sLastValue)) sCopyEdit.setText("1");
            }
        });
        p.addView(sValueEdit);
        LinearLayout r2 = row();
        r2.addView(text("แท็กที่", 13, false));
        sCopyEdit = number(1);
        r2.addView(sCopyEdit);
        sHexBox = new CheckBox(this);
        sHexBox.setText("เขียนเป็น HEX ดิบ");
        r2.addView(sHexBox);
        p.addView(r2);
        sWriteBtn = button("เขียน", v -> writeSingle());
        sWriteBtn.setTextSize(18);
        p.addView(sWriteBtn);
        sMsgView = text("", 15, true);
        p.addView(sMsgView);
        p.addView(text("แท็กที่ 1, 2 = ค่าเดียวกันแต่ EPC ไม่ซ้ำ (เลขนับขึ้นเองหลังเขียน) · ปุ่มยิง = สแกนหา", 11, false));
        sAdapter = new RowAdapter();
        ListView lv = new ListView(this);
        lv.setAdapter(sAdapter);
        lv.setOnItemClickListener((parent, view, pos, id) -> {
            synchronized (lock) { if (pos < sFound.size()) sSel = sFound.get(pos).epc; }
            render();
        });
        lv.setOnItemLongClickListener((parent, view, pos, id) -> { copy(((Row) sAdapter.getItem(pos)).title); return true; });
        p.addView(lv, fill());
        return p;
    }

    private View buildBatch() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        LinearLayout r1 = row();
        r1.addView(button("โหลดไฟล์ (xlsx/csv)", v -> pickFile(REQ_WRITE)), weight());
        r1.addView(button("วางข้อความ", v -> pasteList(REQ_WRITE)), weight());
        p.addView(r1);
        LinearLayout r2 = row();
        r2.addView(text("แท็กต่อค่า", 13, false));
        wCopiesEdit = number(wCopies);
        r2.addView(wCopiesEdit);
        p.addView(r2);
        wValue = text("-", 28, true);
        wValue.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        p.addView(wValue);
        LinearLayout r3 = row();
        wCopyInfo = text("", 16, true);
        r3.addView(wCopyInfo, weight());
        wProgress = text("", 16, true);
        wProgress.setGravity(Gravity.END);
        r3.addView(wProgress, weight());
        p.addView(r3);
        wMsgView = text("", 15, true);
        p.addView(wMsgView);
        LinearLayout r4 = row();
        writeBtn = button("เริ่มเขียน", v -> { if (mode == Mode.WRITE) stopMode(); else startMode(Mode.WRITE); });
        r4.addView(writeBtn, weight());
        r4.addView(button("◀", v -> { synchronized (lock) { if (wIdx > 0) wIdx--; } saveState(); render(); }));
        r4.addView(button("▶", v -> { synchronized (lock) { if (wIdx < wList.size() - 1) wIdx++; } saveState(); render(); }));
        p.addView(r4);
        LinearLayout r5 = row();
        r5.addView(button("เริ่มนับใหม่", v -> confirm("เริ่มเขียนรายการนี้ใหม่ตั้งแต่ค่าแรก? (รายการยังอยู่)", () -> {
            stopMode();
            synchronized (lock) { for (Item it : wList) { it.done.clear(); it.hex.clear(); } wIdx = 0; }
            wmsg("", Color.DKGRAY); saveState(); render();
        })), weight());
        r5.addView(button("ส่งออกผล", v -> exportWrite()), weight());
        p.addView(r5);
        wAdapter = new RowAdapter();
        wListView = new ListView(this);
        wListView.setAdapter(wAdapter);
        wListView.setOnItemClickListener((parent, view, position, id) -> { synchronized (lock) { wIdx = position; } wWaitRemoval = false; saveState(); render(); });
        p.addView(wListView, fill());
        return p;
    }

    private View buildReset() {
        LinearLayout p = panel();
        p.addView(text("รีเซ็ตแท็ก: เขียนค่าสุ่มทับ แท็กจะกลายเป็นแท็กเปล่า เขียนใหม่ได้", 13, false));
        LinearLayout r = row();
        r.addView(text("กำลังเขียน", 13, false));
        rPowerEdit = number(writePower);
        r.addView(rPowerEdit);
        r.addView(text("dBm", 13, false));
        p.addView(r);
        rTextOnlyBox = new CheckBox(this);
        rTextOnlyBox.setText("เฉพาะแท็กที่มีข้อความ (เคยเขียนรหัสไว้)");
        rTextOnlyBox.setChecked(rTextOnly);
        p.addView(rTextOnlyBox);
        p.addView(text("ตั้งกำลังต่ำไว้ - ทุกแท็กที่เข้าเงื่อนไขและอ่านถึงจะถูกรีเซ็ต", 12, false));
        LinearLayout r2 = row();
        resetBtn = button("เริ่มรีเซ็ต", v -> { if (mode == Mode.RESET) stopMode(); else startMode(Mode.RESET); });
        r2.addView(resetBtn, weight());
        rCountView = text("0", 24, true);
        rCountView.setGravity(Gravity.END);
        r2.addView(rCountView, weight());
        p.addView(r2);
        rMsgView = text("", 14, true);
        p.addView(rMsgView);
        rAdapter = new RowAdapter();
        ListView lv = new ListView(this);
        lv.setAdapter(rAdapter);
        p.addView(lv, fill());
        return p;
    }

    private View buildSetup() {
        LinearLayout p = panel();
        LinearLayout r = row();
        r.addView(text("กำลังอ่าน (สแกน/ตรวจ)", 13, false));
        readPowerEdit = number(readPower);
        r.addView(readPowerEdit);
        p.addView(r);
        LinearLayout r2 = row();
        r2.addView(text("กำลังเขียน/รีเซ็ต", 13, false));
        writePowerEdit = number(writePower);
        r2.addView(writePowerEdit);
        p.addView(r2);
        LinearLayout r3 = row();
        r3.addView(button("บันทึก", v -> { readEdits(); saveState(); toast("บันทึกแล้ว"); render(); }), weight());
        r3.addView(button("เปิดโมดูลใหม่", v -> {
            stopMode();
            status("กำลังเปิดโมดูลใหม่...", GRAY);
            worker.submit(() -> {
                uhf.close();
                boolean ok = uhf.open();
                ui.post(() -> { status(ok ? "พร้อม · " + uhf.info : "เปิดโมดูลไม่ได้: " + uhf.error, ok ? GREEN : RED); setupInfo.setText(infoText()); });
            });
        }), weight());
        p.addView(r3);
        setupInfo = text(infoText(), 12, false);
        p.addView(setupInfo);
        return p;
    }

    private String infoText() {
        String v = "";
        try { v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Throwable ignored) {}
        return "แอป " + v + "\nโมดูล: " + (uhf.isOpen() ? uhf.info : "ยังไม่เปิด " + uhf.error)
                + "\n\nกำลังอ่าน 5-33 dBm (สแกนตะกร้าใช้สูง เช่น 30)\nกำลังเขียน ใช้ต่ำ (5-15) จะได้เขียนเฉพาะแท็กที่อยู่ใกล้หัวอ่าน"
                + "\n\nไฟล์รายการ: Excel (.xlsx) หรือ .csv/.txt คอลัมน์ไหนก็ได้";
    }

    // ------------------------------------------------------------ render --
    private final Runnable renderTick = new Runnable() {
        @Override public void run() { render(); ui.postDelayed(this, 400); }
    };

    private void render() {
        if (scanBtn == null) return;
        scanBtn.setText(mode == Mode.SCAN ? "หยุด" : "เริ่มสแกน");
        verifyBtn.setText(mode == Mode.VERIFY ? "หยุด" : "เริ่มตรวจ");
        writeBtn.setText(mode == Mode.WRITE ? "หยุด" : "เริ่มเขียน");
        resetBtn.setText(mode == Mode.RESET ? "หยุด" : "เริ่มรีเซ็ต");
        for (Button b : new Button[]{scanBtn, verifyBtn, writeBtn, resetBtn}) b.setBackgroundColor(b.getText().equals("หยุด") ? RED : GREEN);
        for (Button b : new Button[]{scanBtn, verifyBtn, writeBtn, resetBtn}) b.setTextColor(Color.WHITE);
        if (tab == 0) renderScan();
        else if (tab == 1) renderVerify();
        else if (tab == 2) renderWrite();
        else if (tab == 3) renderReset();
    }

    private void renderScan() {
        // group by label: the 2 tags of a pair show as one value
        LinkedHashMap<String, int[]> groups = new LinkedHashMap<>();   // label -> {tags, reads, bestRssi}
        LinkedHashMap<String, List<String>> epcs = new LinkedHashMap<>();
        synchronized (lock) {
            for (Map.Entry<String, Seen> e : scanTags.entrySet()) {
                String l = Txt.label(e.getKey());
                int[] g = groups.get(l);
                if (g == null) { g = new int[]{0, 0, -999}; groups.put(l, g); epcs.put(l, new ArrayList<>()); }
                epcs.get(l).add(e.getKey());
                g[0]++; g[1] += e.getValue().reads; g[2] = Math.max(g[2], e.getValue().rssi);
            }
        }
        List<Row> rows = new ArrayList<>();
        int tags = 0;
        for (Map.Entry<String, int[]> e : groups.entrySet()) {
            int[] g = e.getValue();
            tags += g[0];
            rows.add(new Row(e.getKey(), (g[0] > 1 ? g[0] + " แท็ก · " : "") + "อ่าน " + g[1] + " ครั้ง · RSSI " + g[2], Color.BLACK, false));
        }
        scanInfo.setText(groups.size() + " ค่า · " + tags + " แท็ก");
        scanRowEpcs = new ArrayList<>(epcs.values());
        scanAdapter.set(rows);
    }

    private static final String[] V_KEYS = {"all", "ok", "short", "none", "over", "unknown"};
    private static final String[] V_NAMES = {"ทั้งหมด", "ครบ", "ขาด", "ยังไม่เจอ", "เกิน", "ไม่อยู่ในรายการ"};
    private static final int[] V_COLORS = {Color.BLACK, GREEN, ORANGE, GRAY, RED, PURPLE};

    private static final class VRow { String v; int found; String st; List<String> epcs = new ArrayList<>(); long last; }

    private List<VRow> vRows(List<VRow> unknownOut) {
        Map<String, VRow> byNorm = new LinkedHashMap<>();
        List<VRow> rows = new ArrayList<>();
        synchronized (lock) {
            for (String v : vList) { VRow r = new VRow(); r.v = v; rows.add(r); byNorm.put(Txt.norm(v), r); }
            Map<String, VRow> unknown = new LinkedHashMap<>();
            for (Map.Entry<String, Long> e : vSeen.entrySet()) {
                String label = Txt.label(e.getKey());
                String n = Txt.norm(label);
                VRow r = byNorm.get(n);
                if (r == null) { r = unknown.get(n); if (r == null) { r = new VRow(); r.v = label; unknown.put(n, r); } }
                r.found++; r.epcs.add(e.getKey()); r.last = Math.max(r.last, e.getValue());
            }
            for (VRow r : unknown.values()) { r.st = "unknown"; unknownOut.add(r); }
        }
        for (VRow r : rows) r.st = r.found == 0 ? "none" : r.found < vExpected ? "short" : r.found == vExpected ? "ok" : "over";
        return rows;
    }

    private int vColor(String st) { for (int i = 0; i < V_KEYS.length; i++) if (V_KEYS[i].equals(st)) return V_COLORS[i]; return Color.BLACK; }
    private String vName(String st) { for (int i = 0; i < V_KEYS.length; i++) if (V_KEYS[i].equals(st)) return V_NAMES[i]; return st; }

    private void renderVerify() {
        List<VRow> unknown = new ArrayList<>();
        List<VRow> rows = vRows(unknown);
        int[] counts = new int[V_KEYS.length];
        counts[0] = rows.size();
        for (VRow r : rows) for (int i = 1; i < 5; i++) if (V_KEYS[i].equals(r.st)) counts[i]++;
        counts[5] = unknown.size();
        // beep when a value becomes complete, low beep for a new tag not in the list
        for (VRow r : rows) if (r.st.equals("ok") && vBeeped.add("ok:" + r.v) && mode == Mode.VERIFY) beep(ToneGenerator.TONE_PROP_BEEP, 80);
        for (VRow r : unknown) if (vBeeped.add("unk:" + r.v) && mode == Mode.VERIFY) beep(ToneGenerator.TONE_PROP_NACK, 150);

        vFilters.removeAllViews();
        for (int i = 0; i < V_KEYS.length; i++) {
            final String k = V_KEYS[i];
            Button b = button(V_NAMES[i] + " " + counts[i], v -> { vFilter = k; render(); });
            b.setTextColor(V_COLORS[i]);
            b.setBackgroundColor(k.equals(vFilter) ? 0xFFDBEAFE : Color.WHITE);
            vFilters.addView(b);
        }
        VRow latest = null;
        for (VRow r : rows) if (r.last > 0 && (latest == null || r.last > latest.last)) latest = r;
        for (VRow r : unknown) if (latest == null || r.last > latest.last) latest = r;
        if (latest != null) {
            long ago = (System.currentTimeMillis() - latest.last) / 1000;
            vLatest.setText(latest.v + "\n" + vName(latest.st) + "  " + latest.found + (latest.st.equals("unknown") ? "" : " / " + vExpected) + "   (" + ago + " วิ.ที่แล้ว)");
            vLatest.setTextColor(vColor(latest.st));
        } else { vLatest.setText(vList.isEmpty() ? "โหลดรายการก่อน" : "ยังไม่เจอแท็ก"); vLatest.setTextColor(GRAY); }
        vSummary.setText(vList.isEmpty() ? "" : "รายการ " + vList.size() + " ค่า · ต้องมี " + vExpected + " แท็กต่อค่า");

        List<VRow> show = new ArrayList<>();
        if (vFilter.equals("all")) { show.addAll(rows); show.addAll(unknown); }
        else if (vFilter.equals("unknown")) show.addAll(unknown);
        else for (VRow r : rows) if (r.st.equals(vFilter)) show.add(r);
        List<Row> out = new ArrayList<>();
        int latestPos = -1;
        for (int i = 0; i < show.size(); i++) {
            VRow r = show.get(i);
            boolean hi = r == latest;
            if (hi) latestPos = i;
            out.add(new Row(r.v, vName(r.st) + " · เจอ " + r.found + (r.st.equals("unknown") ? "" : " / " + vExpected), vColor(r.st), hi));
        }
        vAdapter.set(out);
        if (vFollow && latestPos >= 0 && mode == Mode.VERIFY && latestPos != lastScrolled) {
            vListView.setSelectionFromTop(latestPos, dp(40));
            lastScrolled = latestPos;
        }
    }
    private int lastScrolled = -1;

    private void renderWrite() {
        wModeSingle.setBackgroundColor(wSingle ? BLUE : 0xFFE5E7EB);
        wModeSingle.setTextColor(wSingle ? Color.WHITE : Color.BLACK);
        wModeBatch.setBackgroundColor(!wSingle ? BLUE : 0xFFE5E7EB);
        wModeBatch.setTextColor(!wSingle ? Color.WHITE : Color.BLACK);
        wSinglePanel.setVisibility(wSingle ? View.VISIBLE : View.GONE);
        wBatchPanel.setVisibility(wSingle ? View.GONE : View.VISIBLE);
        if (wSingle) { renderSingle(); return; }
        List<Row> rows = new ArrayList<>();
        Item cur = null;
        int doneValues = 0;
        synchronized (lock) {
            for (int i = 0; i < wList.size(); i++) {
                Item it = wList.get(i);
                boolean complete = it.done.size() >= wCopies;
                if (complete) doneValues++;
                if (i == wIdx) cur = it;
                rows.add(new Row((i + 1) + ". " + label(it.v), (complete ? "✓ " : "") + it.done.size() + "/" + wCopies, complete ? GREEN : Color.BLACK, i == wIdx));
            }
        }
        wAdapter.set(rows);
        if (cur != null) {
            wValue.setText(label(cur.v));
            wCopyInfo.setText("แท็กที่ " + Math.min(cur.done.size() + 1, wCopies) + " จาก " + wCopies + (cur.done.size() >= wCopies ? " ✓" : ""));
        } else { wValue.setText("-"); wCopyInfo.setText(""); }
        wProgress.setText(doneValues + " / " + wList.size());
        wMsgView.setText(wMsg);
        wMsgView.setTextColor(wMsgColor);
    }

    private void renderSingle() {
        List<Row> rows = new ArrayList<>();
        String sel;
        synchronized (lock) {
            sel = sSel;
            for (Uhf.Tag t : sFound) {
                String txt = Txt.text(t.epc);
                rows.add(new Row(txt.isEmpty() ? "(ไม่มีข้อความ)" : txt, t.epc + " · RSSI " + t.rssi, Color.DKGRAY, t.epc.equals(sel)));
            }
        }
        sAdapter.set(rows);
        sSelView.setText(sel == null ? "ยังไม่ได้เลือกแท็ก - กด สแกนหาแท็ก" : "แท็กที่เลือก: " + Txt.label(sel));
        sMsgView.setText(sMsg);
        sMsgView.setTextColor(sMsgColor);
        sWriteBtn.setEnabled(!sBusy);
        sWriteBtn.setBackgroundColor(sBusy ? GRAY : GREEN);
        sWriteBtn.setTextColor(Color.WHITE);
    }

    private void smsg(String s, int color) { sMsg = s; sMsgColor = color; ui.post(this::render); }

    private void findTags() {
        if (sBusy) return;
        if (mode != Mode.IDLE) stopMode();
        readEdits();
        sBusy = true;
        smsg("กำลังหาแท็ก...", Color.DKGRAY);
        worker.submit(() -> {
            try {
                if (!uhf.open()) { smsg("เปิดโมดูลไม่ได้: " + uhf.error, RED); return; }
                uhf.power(writePower, writePower);
                LinkedHashMap<String, Uhf.Tag> all = new LinkedHashMap<>();
                for (int i = 0; i < 4; i++) for (Uhf.Tag t : uhf.inventory(150).values()) {
                    Uhf.Tag o = all.get(t.epc);
                    if (o == null) all.put(t.epc, t); else { o.reads += t.reads; o.rssi = Math.max(o.rssi, t.rssi); }
                }
                List<Uhf.Tag> l = new ArrayList<>(all.values());
                l.sort((a, b) -> b.rssi - a.rssi);
                synchronized (lock) {
                    sFound = l;
                    if (sSel == null || !all.containsKey(sSel)) sSel = l.isEmpty() ? null : l.get(0).epc;
                }
                if (l.isEmpty()) { smsg("ไม่เจอแท็ก - เอาเข้าใกล้หัว หรือเพิ่มกำลังเขียน", RED); beep(ToneGenerator.TONE_PROP_NACK, 150); }
                else { smsg("เจอ " + l.size() + " แท็ก" + (l.size() > 1 ? " - แตะเลือกแท็กที่จะเขียน (แรงสุดอยู่บน)" : ""), Color.DKGRAY); beep(ToneGenerator.TONE_PROP_BEEP, 60); }
            } finally { sBusy = false; ui.post(this::render); }
        });
    }

    private void writeSingle() {
        if (sBusy) return;
        readEdits();
        final String old;
        synchronized (lock) { old = sSel; }
        if (old == null) { toast("สแกนหาแท็ก แล้วเลือกก่อน"); return; }
        String v = sValueEdit.getText().toString().trim();
        final boolean raw = sHexBox.isChecked();
        final int copyNo = clamp(intOf(sCopyEdit, 1), 1, 255);
        final String hex;
        if (raw) {
            hex = v.replaceAll("\\s", "").toUpperCase(Locale.US);
            if (!hex.matches("[0-9A-F]+") || hex.length() % 4 != 0 || hex.length() > 64) { toast("HEX ต้องเป็น 0-9 A-F ยาวทีละ 4 ตัว (สูงสุด 64)"); return; }
        } else {
            if (v.isEmpty()) { toast("ใส่ข้อความก่อน"); return; }
            if (!Txt.printable(v)) { toast("ใช้ได้แค่ A-Z 0-9 และสัญลักษณ์ภาษาอังกฤษ"); return; }
            hex = Txt.epcFor(v, copyNo, wNoDash);
            if (hex.length() > 64) { toast("ข้อความยาวเกิน (สูงสุดประมาณ 30 ตัวอักษร)"); return; }
        }
        if (mode != Mode.IDLE) stopMode();
        sBusy = true;
        smsg("กำลังเขียน...", Color.DKGRAY);
        worker.submit(() -> {
            try {
                if (!uhf.open()) { smsg("เปิดโมดูลไม่ได้: " + uhf.error, RED); return; }
                uhf.power(writePower, writePower);
                boolean ok = uhf.writeEpc(old, hex);
                Map<String, Uhf.Tag> after = uhf.inventory(200);
                if (!ok) ok = after.containsKey(hex) && !after.containsKey(old);
                if (ok) {
                    synchronized (lock) {
                        List<Uhf.Tag> l = new ArrayList<>();
                        for (Uhf.Tag t : sFound) l.add(t.epc.equals(old) ? retag(t, hex) : t);
                        sFound = l;
                        sSel = hex;
                    }
                    beep(ToneGenerator.TONE_PROP_BEEP2, 150);
                    smsg("✓ เขียนแล้ว: " + Txt.label(hex) + (raw ? "" : "  (แท็กที่ " + copyNo + ")"), GREEN);
                    if (!raw) ui.post(() -> { sLastValue = v; sCopyEdit.setText(String.valueOf(copyNo + 1)); });
                } else {
                    beep(ToneGenerator.TONE_PROP_NACK, 200);
                    smsg("✗ เขียนไม่ผ่าน (" + uhf.error + ") - ถือแท็กนิ่งๆ ใกล้หัว แล้วกดใหม่", RED);
                }
            } finally { sBusy = false; ui.post(this::render); }
        });
    }

    private static Uhf.Tag retag(Uhf.Tag t, String epc) { Uhf.Tag n = new Uhf.Tag(epc); n.rssi = t.rssi; n.reads = t.reads; return n; }

    // ------------------------------------------------------------ copy --
    private void copy(String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("rfid", s));
        Toast.makeText(this, "คัดลอกแล้ว: " + (s.length() > 40 ? s.substring(0, 40) + "…" : s), Toast.LENGTH_SHORT).show();
    }

    private void copyAllScan() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < scanAdapter.getCount(); i++) b.append(((Row) scanAdapter.getItem(i)).title).append('\n');
        if (b.length() == 0) { toast("ยังไม่มีแท็ก"); return; }
        copy(b.toString().trim());
    }

    private void scanMenu(int pos) {
        if (pos >= scanRowEpcs.size()) return;
        final String title = ((Row) scanAdapter.getItem(pos)).title;
        final List<String> epcs = new ArrayList<>(scanRowEpcs.get(pos));
        List<String> items = new ArrayList<>();
        items.add("คัดลอกข้อความ");
        items.add("คัดลอก EPC");
        for (String e : epcs) items.add("เขียนแท็กนี้ใหม่: " + e);
        new AlertDialog.Builder(this).setTitle(title).setItems(items.toArray(new String[0]), (d, w) -> {
            if (w == 0) copy(title);
            else if (w == 1) copy(String.join("\n", epcs));
            else {
                String epc = epcs.get(w - 2);
                stopMode();
                synchronized (lock) {
                    Uhf.Tag t = new Uhf.Tag(epc);
                    Seen s = scanTags.get(epc);
                    if (s != null) { t.rssi = s.rssi; t.reads = s.reads; }
                    sFound = new ArrayList<>();
                    sFound.add(t);
                    sSel = epc;
                }
                wSingle = true;
                prefs.edit().putBoolean("wSingle", true).apply();
                String txt = Txt.text(epc);
                showTab(2);
                sValueEdit.setText(txt);
                sValueEdit.setSelection(txt.length());
                smsg("แก้ข้อความ แล้วกด เขียน", Color.DKGRAY);
            }
        }).show();
    }

    private String label(String v) { return wNoDash ? v.replace("-", "") : v; }

    private void renderReset() {
        rCountView.setText(rCount + " อัน");
        rMsgView.setText(rMsg);
        List<Row> rows = new ArrayList<>();
        synchronized (lock) { for (String s : rLog) rows.add(new Row(s, "", Color.BLACK, false)); }
        rAdapter.set(rows);
    }

    // ------------------------------------------------------- list import --
    private void pickFile(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/*", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream", "application/vnd.ms-excel"});
        try { startActivityForResult(i, req); } catch (Throwable t) { toast("เปิดตัวเลือกไฟล์ไม่ได้: " + t.getMessage()); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            List<List<String>> table = Txt.readTable(in, uri.getLastPathSegment());
            chooseColumn(table, req);
        } catch (Throwable t) {
            toast("อ่านไฟล์ไม่ได้: " + t.getMessage());
        }
    }

    private void pasteList(int req) {
        EditText e = new EditText(this);
        e.setMinLines(6);
        e.setGravity(Gravity.TOP);
        e.setHint("วางรายการ บรรทัดละค่า");
        new AlertDialog.Builder(this).setTitle("วางรายการ").setView(e)
                .setPositiveButton("ต่อไป", (d, w) -> chooseColumn(Txt.rows(e.getText().toString()), req))
                .setNegativeButton("ยกเลิก", null).show();
    }

    private void chooseColumn(List<List<String>> table, int req) {
        if (table.isEmpty()) { toast("ไม่พบข้อมูลในไฟล์"); return; }
        int cols = 0;
        for (List<String> r : table) cols = Math.max(cols, r.size());
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        CheckBox header = new CheckBox(this);
        header.setText("แถวแรกเป็นหัวตาราง");
        box.addView(header);
        box.addView(text("เลือกคอลัมน์ที่เป็นรหัส:", 13, true));
        RadioGroup g = new RadioGroup(this);
        for (int c = 0; c < cols; c++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + c);
            String s1 = c < table.get(0).size() ? table.get(0).get(c) : "";
            String s2 = table.size() > 1 && c < table.get(1).size() ? table.get(1).get(c) : "";
            rb.setText("คอลัมน์ " + (char) ('A' + Math.min(c, 25)) + ":  " + s1 + (s2.isEmpty() ? "" : " / " + s2));
            g.addView(rb);
        }
        g.check(1000);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(g);
        box.addView(sv);
        new AlertDialog.Builder(this).setTitle(table.size() + " แถว").setView(box)
                .setPositiveButton("ใช้รายการนี้", (d, w) -> {
                    int col = Math.max(0, g.getCheckedRadioButtonId() - 1000);
                    List<String> values = Txt.column(table, col, header.isChecked());
                    List<String> bad = new ArrayList<>();
                    for (String v : values) if (!Txt.printable(v)) bad.add(v);
                    values.removeAll(bad);
                    if (values.isEmpty()) { toast("คอลัมน์นี้ไม่มีค่า"); return; }
                    if (req == REQ_VERIFY) setVerifyList(values); else setWriteList(values);
                    toast(values.size() + " ค่า" + (bad.isEmpty() ? "" : " (ข้าม " + bad.size() + " ค่าที่มีภาษาไทย/อักษรพิเศษ)"));
                })
                .setNegativeButton("ยกเลิก", null).show();
    }

    private void setVerifyList(List<String> values) {
        Runnable apply = () -> {
            synchronized (lock) { vList = values; }
            readEdits(); saveState(); render();
        };
        if (!vSeen.isEmpty()) {
            new AlertDialog.Builder(this).setMessage("ล้างผลที่ตรวจไว้ก่อนหน้าด้วยไหม?")
                    .setPositiveButton("ล้าง", (d, w) -> { synchronized (lock) { vSeen.clear(); vBeeped.clear(); } apply.run(); })
                    .setNegativeButton("เก็บไว้", (d, w) -> apply.run()).show();
        } else apply.run();
    }

    private void setWriteList(List<String> values) {
        Runnable apply = () -> {
            stopMode();
            synchronized (lock) {
                wList = new ArrayList<>();
                for (String v : values) { Item it = new Item(); it.v = v; wList.add(it); }
                wIdx = 0;
            }
            readEdits(); wmsg("", Color.DKGRAY); saveState(); render();
        };
        boolean progress = false;
        for (Item it : wList) if (!it.done.isEmpty()) progress = true;
        if (progress) confirm("แทนรายการเดิม (ความคืบหน้าเดิมจะหาย)?", apply); else apply.run();
    }

    // ------------------------------------------------------------ export --
    private void exportScan() {
        StringBuilder s = new StringBuilder("label,epc,reads,rssi\n");
        synchronized (lock) { for (Map.Entry<String, Seen> e : scanTags.entrySet()) s.append(csv(Txt.text(e.getKey()))).append(',').append(e.getKey()).append(',').append(e.getValue().reads).append(',').append(e.getValue().rssi).append('\n'); }
        save("rfid-scan", s.toString());
    }

    private void exportVerify() {
        List<VRow> unknown = new ArrayList<>();
        List<VRow> rows = vRows(unknown);
        rows.addAll(unknown);
        StringBuilder s = new StringBuilder("value,need,found,status,epc\n");
        for (VRow r : rows) s.append(csv(r.v)).append(',').append(r.st.equals("unknown") ? "" : String.valueOf(vExpected)).append(',').append(r.found).append(',').append(vName(r.st)).append(',').append(csv(String.join(" ", r.epcs))).append('\n');
        save("rfid-verify", s.toString());
    }

    private void exportWrite() {
        StringBuilder s = new StringBuilder("value,tag_no,old_epc,new_epc\n");
        synchronized (lock) {
            for (Item it : wList) for (int i = 0; i < it.done.size(); i++)
                s.append(csv(it.v)).append(',').append(i + 1).append(',').append(it.done.get(i)).append(',').append(i < it.hex.size() ? it.hex.get(i) : "").append('\n');
        }
        save("rfid-write", s.toString());
    }

    private static String csv(String v) { return "\"" + v.replace("\"", "\"\"") + "\""; }

    private void save(String base, String content) {
        String name = base + "-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".csv";
        byte[] data = ("﻿" + content).getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                try (OutputStream o = getContentResolver().openOutputStream(uri)) { o.write(data); }
            } else {
                java.io.File f = new java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name);
                try (OutputStream o = new java.io.FileOutputStream(f)) { o.write(data); }
            }
            toast("บันทึกแล้ว: Download/" + name);
        } catch (Throwable t) { toast("บันทึกไม่ได้: " + t.getMessage()); }
    }

    // ------------------------------------------------------- persistence --
    private void readEdits() {
        vExpected = clamp(intOf(vExpectedEdit, vExpected), 1, 20);
        int copies = clamp(intOf(wCopiesEdit, wCopies), 1, 10);
        synchronized (lock) { wCopies = copies; }
        wNoDash = wNoDashBox != null && wNoDashBox.isChecked();
        rTextOnly = rTextOnlyBox == null || rTextOnlyBox.isChecked();
        readPower = clamp(intOf(readPowerEdit, readPower), 5, 33);
        int wp = writePower;
        if (tab == 2) wp = intOf(wPowerEdit, wp);
        else if (tab == 3) wp = intOf(rPowerEdit, wp);
        else wp = intOf(writePowerEdit, wp);
        writePower = clamp(wp, 5, 33);
        syncPowerEdits();
    }

    private void syncPowerEdits() {
        for (EditText e : new EditText[]{wPowerEdit, rPowerEdit, writePowerEdit}) if (e != null && !e.hasFocus()) e.setText(String.valueOf(writePower));
        if (readPowerEdit != null && !readPowerEdit.hasFocus()) readPowerEdit.setText(String.valueOf(readPower));
    }

    private void saveState() {
        try {
            JSONObject o = new JSONObject();
            synchronized (lock) {
                o.put("vList", new JSONArray(vList));
                JSONObject seen = new JSONObject();
                for (Map.Entry<String, Long> e : vSeen.entrySet()) seen.put(e.getKey(), e.getValue());
                o.put("vSeen", seen);
                JSONArray w = new JSONArray();
                for (Item it : wList) {
                    JSONObject j = new JSONObject();
                    j.put("v", it.v);
                    j.put("done", new JSONArray(it.done));
                    j.put("hex", new JSONArray(it.hex));
                    w.put(j);
                }
                o.put("wList", w);
                o.put("wIdx", wIdx);
                o.put("wCopies", wCopies);
            }
            o.put("vExpected", vExpected);
            o.put("wNoDash", wNoDash);
            o.put("readPower", readPower);
            o.put("writePower", writePower);
            prefs.edit().putString("state", o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private void loadState() {
        try {
            JSONObject o = new JSONObject(prefs.getString("state", "{}"));
            JSONArray vl = o.optJSONArray("vList");
            if (vl != null) for (int i = 0; i < vl.length(); i++) vList.add(vl.getString(i));
            JSONObject seen = o.optJSONObject("vSeen");
            if (seen != null) { java.util.Iterator<String> k = seen.keys(); while (k.hasNext()) { String e = k.next(); vSeen.put(e, seen.getLong(e)); } }
            JSONArray w = o.optJSONArray("wList");
            if (w != null) for (int i = 0; i < w.length(); i++) {
                JSONObject j = w.getJSONObject(i);
                Item it = new Item();
                it.v = j.getString("v");
                JSONArray d = j.optJSONArray("done");
                if (d != null) for (int k = 0; k < d.length(); k++) it.done.add(d.getString(k));
                JSONArray h = j.optJSONArray("hex");
                if (h != null) for (int k = 0; k < h.length(); k++) it.hex.add(h.getString(k));
                wList.add(it);
            }
            wIdx = o.optInt("wIdx", 0);
            wCopies = o.optInt("wCopies", 2);
            vExpected = o.optInt("vExpected", 2);
            wNoDash = o.optBoolean("wNoDash", false);
            readPower = o.optInt("readPower", 30);
            writePower = o.optInt("writePower", 10);
            for (VRow r : vRows(new ArrayList<>())) if ("ok".equals(r.st)) vBeeped.add("ok:" + r.v);
        } catch (Throwable ignored) {}
    }

    // ----------------------------------------------------------- helpers --
    private void status(String s, int color) {
        ui.post(() -> { status.setText(s); status.setBackgroundColor(color); });
    }

    private void wmsg(String s, int color) { wMsg = s; wMsgColor = color; }

    private void beep(int t, int ms) {
        try { if (tone != null) tone.startTone(t, ms); } catch (Throwable ignored) {}
    }

    private void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private void confirm(String msg, Runnable yes) {
        new AlertDialog.Builder(this).setMessage(msg).setPositiveButton("ตกลง", (d, w) -> yes.run()).setNegativeButton("ยกเลิก", null).show();
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }
    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static String time() { return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()); }

    private static int intOf(EditText e, int def) {
        if (e == null) return def;
        try { return Integer.parseInt(e.getText().toString().trim()); } catch (Throwable t) { return def; }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.BLACK);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(4), dp(2), dp(4), dp(2));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private EditText number(int v) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(v));
        e.setMinEms(2);
        e.setSelectAllOnFocus(true);
        return e;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private static LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); }
    private static LinearLayout.LayoutParams fill() { return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f); }

    // ---------------------------------------------------------- list rows --
    static final class Row {
        final String title, sub; final int color; final boolean hi;
        Row(String title, String sub, int color, boolean hi) { this.title = title; this.sub = sub; this.color = color; this.hi = hi; }
    }

    final class RowAdapter extends BaseAdapter {
        private List<Row> rows = new ArrayList<>();
        void set(List<Row> r) { rows = r; notifyDataSetChanged(); }
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View convert, ViewGroup parent) {
            LinearLayout v = (LinearLayout) convert;
            if (v == null) {
                v = new LinearLayout(MainActivity.this);
                v.setOrientation(LinearLayout.VERTICAL);
                v.setPadding(dp(8), dp(6), dp(8), dp(6));
                TextView a = new TextView(MainActivity.this);
                a.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                a.setTextSize(15);
                TextView b = new TextView(MainActivity.this);
                b.setTextSize(12);
                v.addView(a);
                v.addView(b);
            }
            Row r = rows.get(i);
            TextView a = (TextView) v.getChildAt(0), b = (TextView) v.getChildAt(1);
            a.setText(r.title);
            a.setTextColor(r.hi ? BLUE : Color.BLACK);
            b.setText(r.sub);
            b.setTextColor(r.color);
            b.setVisibility(r.sub.isEmpty() ? View.GONE : View.VISIBLE);
            v.setBackgroundColor(r.hi ? 0xFFDBEAFE : Color.WHITE);
            return v;
        }
    }
}
