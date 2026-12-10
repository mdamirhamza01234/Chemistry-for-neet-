package com.neet.chemistry;

import android.content.Context;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Downloads a big PDF (Google Drive "anyone with the link") once and keeps it inside the app for good. */
@CapacitorPlugin(name = "PdfFetch")
public class PdfFetchPlugin extends Plugin {

    private volatile boolean running = false;

    private File dir() {
        File d = new File(getContext().getFilesDir(), "pdfs");
        d.mkdirs();
        return d;
    }

    private static String safe(String n) {
        return n == null ? "x" : n.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static boolean isPdf(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[5];
            return in.read(b) == 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F';
        } catch (Exception e) {
            return false;
        }
    }

    @PluginMethod
    public void has(PluginCall call) {
        File f = new File(dir(), safe(call.getString("name")) + ".pdf");
        JSObject o = new JSObject();
        o.put("exists", f.exists() && f.length() > 1000);
        o.put("path", f.getAbsolutePath());
        call.resolve(o);
    }

    @PluginMethod
    public void remove(PluginCall call) {
        new File(dir(), safe(call.getString("name")) + ".pdf").delete();
        call.resolve();
    }

    private void progress(String name, long done, long total) {
        JSObject o = new JSObject();
        o.put("name", name);
        o.put("done", done);
        o.put("total", total);
        o.put("pct", total > 0 ? (int) (done * 100 / total) : -1);
        notifyListeners("progress", o);
    }

    private static String driveId(String u) {
        Matcher m = Pattern.compile("/d/([A-Za-z0-9_-]{10,})").matcher(u);
        if (m.find()) return m.group(1);
        m = Pattern.compile("[?&]id=([A-Za-z0-9_-]{10,})").matcher(u);
        if (m.find()) return m.group(1);
        return null;
    }

    @PluginMethod
    public void get(final PluginCall call) {
        final String name = safe(call.getString("name"));
        final String url = call.getString("url");
        final File out = new File(dir(), name + ".pdf");
        if (out.exists() && out.length() > 1000 && isPdf(out)) {
            JSObject o = new JSObject();
            o.put("path", out.getAbsolutePath());
            o.put("cached", true);
            call.resolve(o);
            return;
        }
        if (url == null || !url.startsWith("https://")) {
            call.reject("no_url");
            return;
        }
        if (running) {
            call.reject("busy");
            return;
        }
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                File tmp = new File(dir(), name + ".part");
                try {
                    String id = driveId(url);
                    String[] tries = id != null
                            ? new String[]{"https://drive.usercontent.google.com/download?id=" + id + "&export=download&confirm=t",
                                    "https://drive.google.com/uc?export=download&confirm=t&id=" + id}
                            : new String[]{url};
                    String err = "download_failed";
                    boolean ok = false;
                    for (String u : tries) {
                        HttpURLConnection con = null;
                        try {
                            con = (HttpURLConnection) new URL(u).openConnection();
                            con.setConnectTimeout(20000);
                            con.setReadTimeout(30000);
                            con.setInstanceFollowRedirects(true);
                            con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) chemistry-neet-app");
                            int code = con.getResponseCode();
                            if (code != 200) {
                                err = "http_" + code;
                                continue;
                            }
                            long total = con.getContentLengthLong();
                            long done = 0, last = 0;
                            try (InputStream in = con.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp)) {
                                byte[] buf = new byte[64 * 1024];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    fo.write(buf, 0, n);
                                    done += n;
                                    long now = System.currentTimeMillis();
                                    if (now - last > 250) {
                                        last = now;
                                        progress(name, done, total);
                                    }
                                }
                            }
                            if (isPdf(tmp)) {
                                ok = true;
                                break;
                            }
                            err = "not_public_or_not_pdf";
                        } catch (Exception e) {
                            err = "net_" + e.getClass().getSimpleName();
                        } finally {
                            if (con != null) con.disconnect();
                        }
                    }
                    if (!ok) {
                        tmp.delete();
                        call.reject(err);
                        return;
                    }
                    if (out.exists()) out.delete();
                    if (!tmp.renameTo(out)) {
                        tmp.delete();
                        call.reject("save_failed");
                        return;
                    }
                    progress(name, out.length(), out.length());
                    JSObject o = new JSObject();
                    o.put("path", out.getAbsolutePath());
                    o.put("cached", false);
                    call.resolve(o);
                } catch (Exception e) {
                    tmp.delete();
                    call.reject("error_" + e.getClass().getSimpleName());
                } finally {
                    running = false;
                }
            }
        }).start();
    }
}
