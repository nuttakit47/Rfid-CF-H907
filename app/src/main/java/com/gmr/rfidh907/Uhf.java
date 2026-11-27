package com.gmr.rfidh907;

import com.handheld.uhfr.UHFRManager;
import com.uhf.api.cls.Reader;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The built-in UHF module of the CF-H907, through the vendor UHFRManager
 * (taken from the device's own RFID app, so it matches this hardware: it
 * powers the module, opens /dev/ttyMT1 and detects which of the 3 module
 * types is fitted). All calls come from one worker thread.
 */
final class Uhf {
    static final class Tag {
        final String epc;
        int rssi;
        int reads;
        Tag(String epc) { this.epc = epc; }
    }

    private UHFRManager m;
    private int curRead = -1, curWrite = -1;
    String info = "";
    String error = "";

    boolean isOpen() { return m != null; }

    boolean open() {
        if (m != null) return true;
        try {
            m = UHFRManager.getInstance();
        } catch (Throwable t) {
            error = "init crashed: " + t;
            m = null;
            return false;
        }
        if (m == null) { error = "module did not answer (UHFRManager.getInstance() == null)"; return false; }
        try {
            Reader.READER_ERR e = m.setPower(30, 30);
            curRead = curWrite = 30;
            m.setRegion(Reader.Region_Conf.RG_NA);  // FCC 902-928, same as the vendor app
            m.setGen2session(0);
            m.setTarget(0);
            String hw = "";
            try { hw = m.getHardware(); } catch (Throwable ignored) {}
            info = "hardware " + hw + " | power " + e;
        } catch (Throwable t) {
            info = "opened, setup error: " + t;
        }
        return true;
    }

    void close() {
        if (m == null) return;
        try { m.close(); } catch (Throwable ignored) {}
        m = null;
        curRead = curWrite = -1;
    }

    /** Sets read/write power (dBm 5-33); skips the call when unchanged. */
    boolean power(int read, int write) {
        if (m == null) return false;
        if (read == curRead && write == curWrite) return true;
        try {
            boolean ok = m.setPower(read, write) == Reader.READER_ERR.MT_OK_ERR;
            if (ok) { curRead = read; curWrite = write; }
            return ok;
        } catch (Throwable t) { return false; }
    }

    /** One inventory of `ms` milliseconds; tags keyed by EPC. */
    Map<String, Tag> inventory(int ms) {
        Map<String, Tag> out = new LinkedHashMap<>();
        if (m == null) return out;
        List<Reader.TAGINFO> list;
        try { list = m.tagInventoryByTimer((short) ms); } catch (Throwable t) { error = "inventory: " + t; return out; }
        if (list == null) return out;
        for (Reader.TAGINFO ti : list) {
            if (ti == null || ti.EpcId == null) continue;
            String epc = Txt.hex(ti.EpcId);
            if (epc.isEmpty()) continue;
            Tag t = out.get(epc);
            if (t == null) { t = new Tag(epc); t.rssi = ti.RSSI; out.put(epc, t); }
            t.rssi = Math.max(t.rssi, ti.RSSI);
            t.reads += Math.max(1, ti.ReadCnt);
        }
        return out;
    }

    /** Writes newHex as the EPC of the tag currently answering with oldEpc. True only on the tag's ACK. */
    boolean writeEpc(String oldEpc, String newHex) {
        if (m == null) return false;
        try {
            Reader.READER_ERR e = m.writeTagEPCByFilter(Txt.bytes(newHex), new byte[4], (short) 1000, Txt.bytes(oldEpc), 1, 2, true);
            error = e == Reader.READER_ERR.MT_OK_ERR ? "" : "write: " + e;
            return e == Reader.READER_ERR.MT_OK_ERR;
        } catch (Throwable t) {
            error = "write: " + t;
            return false;
        } finally {
            // the write leaves an EPC filter set in the module; clear it or every
            // later inventory only sees the old EPC
            try { m.setCancleInventoryFilter(); } catch (Throwable ignored) {}
        }
    }
}
