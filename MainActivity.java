package com.neet.chemistry;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(GemmaPlugin.class);
        registerPlugin(AppUpdaterPlugin.class);
        registerPlugin(PdfFetchPlugin.class);
        super.onCreate(savedInstanceState);
        try { getBridge().getWebView().getSettings().setMediaPlaybackRequiresUserGesture(false); } catch (Throwable ignored) { }
        UpdateChecker.init(this);
    }
}
