package com.neet.chemistry;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.mediapipe.tasks.genai.llminference.LlmInference;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** On-device Gemma (MediaPipe LLM Inference). The model file is copied once into app storage and reused. */
@CapacitorPlugin(name = "Gemma")
public class GemmaPlugin extends Plugin {

    private LlmInference llm;
    private String loadedId = "";
    private final Object lock = new Object();

    private String safeId(String id) {
        if (id == null) return "";
        return id.replaceAll("[^A-Za-z0-9_-]", "");
    }

    private File mf(String id) {
        id = safeId(id);
        return new File(getContext().getFilesDir(), id.isEmpty() || id.equals("gemma") ? "gemma.task" : "m_" + id + ".task");
    }

    private File pf(String id) {
        id = safeId(id);
        return new File(getContext().getFilesDir(), id.isEmpty() || id.equals("gemma") ? "gemma.part" : "m_" + id + ".part");
    }

    private File modelFile() {
        return mf("");
    }

    @PluginMethod
    public void ramInfo(PluginCall call) {
        JSObject r = new JSObject();
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getContext().getSystemService(android.content.Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            r.put("totalMb", (int) (mi.totalMem / (1024L * 1024L)));
        } catch (Throwable t) {
            r.put("totalMb", 0);
        }
        call.resolve(r);
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject r = new JSObject();
        String id = call.getString("id", "");
        File f = mf(id);
        r.put("hasModel", f.exists() && f.length() > 1000000L);
        r.put("loaded", llm != null && id.equals(loadedId));
        r.put("loadedId", loadedId);
        File pfl = pf(id);
        r.put("partial", pfl.exists() ? pfl.length() : 0);
        call.resolve(r);
    }

    @PluginMethod
    public void pickModel(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(call, i, "pickResult");
    }

    @ActivityCallback
    private void pickResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("File select nahi hui.");
            return;
        }
        final Uri uri = result.getData().getData();
        new Thread(() -> copyModel(call, uri)).start();
    }

    private long sizeOf(Uri uri) {
        try (Cursor c = getContext().getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private void copyModel(PluginCall call, Uri uri) {
        File tmp = new File(getContext().getFilesDir(), "gemma.tmp");
        try {
            long size = sizeOf(uri);
            long total = 0;
            int last = -1;
            try (InputStream in = getContext().getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new Exception("File khul nahi payi.");
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                    if (size > 0) {
                        int pct = (int) (total * 100L / size);
                        if (pct != last) {
                            last = pct;
                            JSObject p = new JSObject();
                            p.put("pct", pct);
                            notifyListeners("progress", p);
                        }
                    }
                }
            }
            synchronized (lock) {
                llm = null;
                File dst = modelFile();
                if (dst.exists()) dst.delete();
                if (!tmp.renameTo(dst)) throw new Exception("Model save nahi ho paya.");
            }
            call.resolve();
        } catch (Throwable t) {
            tmp.delete();
            call.reject("Copy fail: " + t.getMessage());
        }
    }

    private volatile boolean dlCancel = false;
    private volatile boolean dlRunning = false;

    private void dlProgress(long done, long total) {
        JSObject p = new JSObject();
        p.put("done", done);
        p.put("total", total);
        p.put("pct", total > 0 ? (int) (done * 100L / total) : 0);
        notifyListeners("dlProgress", p);
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        dlCancel = true;
        call.resolve();
    }

    @PluginMethod
    public void deleteModel(PluginCall call) {
        synchronized (lock) {
            String id = call.getString("id", "");
            if (id.equals(loadedId)) llm = null;
            mf(id).delete();
            pf(id).delete();
        }
        call.resolve();
    }

    /** Resumable download. The Authorization header is sent only to the first host (huggingface.co), never to the CDN it redirects to. */
    @PluginMethod
    public void download(final PluginCall call) {
        final String url0 = call.getString("url");
        final String token = call.getString("token", "");
        final String mid = call.getString("id", "");
        if (url0 == null || !url0.startsWith("https://")) {
            call.reject("bad_url");
            return;
        }
        if (dlRunning) {
            call.reject("busy");
            return;
        }
        dlRunning = true;
        dlCancel = false;
        new Thread(() -> {
            File part = pf(mid);
            HttpURLConnection con = null;
            try {
                long have = part.exists() ? part.length() : 0;
                String url = url0;
                boolean sendAuth = token != null && !token.isEmpty();
                for (int hop = 0; hop < 6; hop++) {
                    con = (HttpURLConnection) new URL(url).openConnection();
                    con.setInstanceFollowRedirects(false);
                    con.setConnectTimeout(20000);
                    con.setReadTimeout(30000);
                    con.setRequestProperty("User-Agent", "skc-physics-app");
                    if (sendAuth && hop == 0) con.setRequestProperty("Authorization", "Bearer " + token);
                    if (have > 0) con.setRequestProperty("Range", "bytes=" + have + "-");
                    int code = con.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String loc = con.getHeaderField("Location");
                        con.disconnect();
                        if (loc == null) throw new Exception("redirect_no_location");
                        url = new URL(new URL(url), loc).toString();
                        sendAuth = false;
                        continue;
                    }
                    break;
                }
                int code = con.getResponseCode();
                if (code == 401 || code == 403) throw new Exception("auth_" + code);
                if (code == 416) { // already complete
                    have = part.length();
                } else if (code != 200 && code != 206) {
                    throw new Exception("http_" + code);
                }
                long total;
                boolean append = false;
                if (code == 206) {
                    String cr = con.getHeaderField("Content-Range"); // bytes a-b/total
                    total = cr != null && cr.contains("/") ? Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim()) : have + con.getContentLengthLong();
                    append = true;
                } else if (code == 200) {
                    total = con.getContentLengthLong();
                    have = 0;
                } else {
                    total = have;
                }
                long free = getContext().getFilesDir().getUsableSpace();
                if (total > 0 && free < (total - (append ? have : 0)) + 50L * 1024 * 1024) throw new Exception("no_space");

                if (code != 416) {
                    long done = have, lastT = 0;
                    try (InputStream in = con.getInputStream();
                         FileOutputStream os = new FileOutputStream(part, append)) {
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (dlCancel) throw new Exception("cancelled");
                            os.write(buf, 0, n);
                            done += n;
                            long now = System.currentTimeMillis();
                            if (now - lastT > 300) {
                                lastT = now;
                                dlProgress(done, total);
                            }
                        }
                    }
                }
                long size = part.length();
                if ((total > 0 && size != total) || size < 1000000L) throw new Exception("incomplete");
                dlProgress(size, size);
                synchronized (lock) {
                    if (mid.equals(loadedId)) llm = null;
                    File dst = mf(mid);
                    if (dst.exists()) dst.delete();
                    if (!part.renameTo(dst)) throw new Exception("Model save nahi ho paya.");
                }
                call.resolve();
            } catch (Throwable t) {
                String m = String.valueOf(t.getMessage());
                call.reject(t instanceof java.net.SocketTimeoutException ? "timeout" : m);
            } finally {
                dlRunning = false;
                if (con != null) con.disconnect();
            }
        }).start();
    }

    @PluginMethod
    public void load(PluginCall call) {
        final String lid = safeId(call.getString("id", ""));
        new Thread(() -> {
            try {
                synchronized (lock) {
                    if (llm != null && !lid.equals(loadedId)) {
                        try { llm.close(); } catch (Throwable ignored) { }
                        llm = null;
                    }
                    if (llm == null) {
                        File f = mf(lid);
                        if (!f.exists()) {
                            call.reject("Model file abhi nahi hai. Choose file se model chuno.");
                            return;
                        }
                        LlmInference.LlmInferenceOptions opts = LlmInference.LlmInferenceOptions.builder()
                                .setModelPath(f.getAbsolutePath())
                                .setMaxTokens(2048)
                                .build();
                        llm = LlmInference.createFromOptions(getContext(), opts);
                        loadedId = lid;
                    }
                }
                call.resolve();
            } catch (Throwable t) {
                call.reject("Gemma load fail: " + t.getMessage());
            }
        }).start();
    }

    @PluginMethod
    public void generate(PluginCall call) {
        final String prompt = call.getString("prompt", "");
        new Thread(() -> {
            try {
                String text;
                synchronized (lock) {
                    if (llm == null) {
                        call.reject("Gemma load nahi hua.");
                        return;
                    }
                    text = llm.generateResponse(prompt);
                }
                JSObject r = new JSObject();
                r.put("text", text);
                call.resolve(r);
            } catch (Throwable t) {
                call.reject("Gemma error: " + t.getMessage());
            }
        }).start();
    }
}
