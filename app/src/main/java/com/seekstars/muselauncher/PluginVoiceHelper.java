package com.seekstars.muselauncher;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 轻量通用插件语音桥（标准 Android TextToSpeech + SpeechRecognizer）：
 * - 懒加载：仅在插件启动时创建，插件关闭立即释放所有语音资源；
 * - 不含任何厂商/系统私有 hack，遵循标准接口，跨平台游戏插件可按需选用 Web Audio 或原生能力。
 */
public final class PluginVoiceHelper {

    public interface Callback {
        void onTtsEvent(String eventName, String utteranceId, String errorMsg);
        void onSttEvent(String eventName, String text, String errorCode);
    }

    private final Context appContext;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextToSpeech tts;
    private volatile boolean ttsReady;
    private volatile boolean released;
    private final List<Voice> cachedChineseVoices = new ArrayList<>();

    private SpeechRecognizer speechRecognizer;
    private boolean sttListening;

    public PluginVoiceHelper(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        initTts();
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(appContext, status -> {
                if (released) {
                    shutdownTtsLocked();
                    return;
                }
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    ttsReady = false;
                    return;
                }
                int res = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    res = tts.setLanguage(Locale.CHINESE);
                }
                ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED);
                refreshVoiceCache();
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        if (utteranceId == null) return;
                        dispatchTts("ttsStart", utteranceId, null);
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        if (utteranceId == null) return;
                        dispatchTts("ttsEnd", utteranceId, null);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        if (utteranceId == null) return;
                        dispatchTts("ttsError", utteranceId, "TTS_ERROR");
                    }

                    @Override
                    public void onError(String utteranceId, int errorCode) {
                        if (utteranceId == null) return;
                        dispatchTts("ttsError", utteranceId, "TTS_ERR_" + errorCode);
                    }
                });
            });
        } catch (Exception e) {
            Log.w("MusePluginVoice", "TTS init failed: " + e.getMessage());
            ttsReady = false;
        }
    }

    private void refreshVoiceCache() {
        synchronized (cachedChineseVoices) {
            cachedChineseVoices.clear();
            if (tts == null) return;
            try {
                Set<Voice> voices = tts.getVoices();
                if (voices == null) return;
                for (Voice v : voices) {
                    if (v == null || v.getLocale() == null) continue;
                    String lang = v.getLocale().getLanguage();
                    if ("zh".equalsIgnoreCase(lang) || "cmn".equalsIgnoreCase(lang)) {
                        cachedChineseVoices.add(v);
                    }
                }
                Collections.sort(cachedChineseVoices, Comparator
                        .comparingInt((Voice v) -> v.isNetworkConnectionRequired() ? 1 : 0)
                        .thenComparingInt(v -> -v.getQuality())
                        .thenComparing(Voice::getName));
            } catch (Exception ignored) {
            }
        }
    }

    public boolean isTtsAvailable() {
        if (released || !ttsReady) return false;
        synchronized (cachedChineseVoices) {
            return !cachedChineseVoices.isEmpty() || tts != null;
        }
    }

    public String listVoicesJson() {
        JSONArray arr = new JSONArray();
        if (released || !ttsReady) return arr.toString();
        synchronized (cachedChineseVoices) {
            if (cachedChineseVoices.isEmpty()) refreshVoiceCache();
            for (Voice v : cachedChineseVoices) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("name", v.getName());
                    o.put("lang", v.getLocale() != null ? v.getLocale().toLanguageTag() : "zh-CN");
                    o.put("gender", inferGender(v.getName()));
                    o.put("quality", v.getQuality());
                    o.put("network", v.isNetworkConnectionRequired());
                    arr.put(o);
                } catch (Exception ignored) {
                }
            }
        }
        return arr.toString();
    }

    public boolean speak(String utteranceId, String text, String optionsJson) {
        if (released || !ttsReady || tts == null || text == null || text.trim().isEmpty()) {
            return false;
        }
        String voiceName = "";
        String desiredGender = "";
        float pitch = 1.0f;
        float rate = 1.0f;
        if (optionsJson != null && !optionsJson.isEmpty()) {
            try {
                JSONObject o = new JSONObject(optionsJson);
                voiceName = o.optString("voiceName", "");
                desiredGender = o.optString("gender", "");
                pitch = clamp((float) o.optDouble("pitch", 1.0), 0.55f, 1.75f);
                rate = clamp((float) o.optDouble("rate", 1.0), 0.65f, 1.55f);
            } catch (Exception ignored) {
            }
        }

        Voice chosen = resolveVoice(voiceName, desiredGender);
        try {
            if (chosen != null) {
                tts.setVoice(chosen);
            } else {
                tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
            }
            tts.setPitch(pitch);
            tts.setSpeechRate(rate);
            int r = tts.speak(text.trim(), TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            return r == TextToSpeech.SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    public void stopTts() {
        if (tts != null) {
            try {
                tts.stop();
            } catch (Exception ignored) {
            }
        }
    }

    public boolean isSttAvailable() {
        if (released) return false;
        try {
            return SpeechRecognizer.isRecognitionAvailable(appContext);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean startStt(String langTag) {
        if (released || !isSttAvailable()) return false;
        final String lang = (langTag == null || langTag.trim().isEmpty()) ? "zh-CN" : langTag.trim();
        mainHandler.post(() -> {
            if (released) return;
            try {
                if (speechRecognizer != null) {
                    try { speechRecognizer.cancel(); } catch (Exception ignored) {}
                } else {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(appContext);
                    speechRecognizer.setRecognitionListener(new RecognitionListener() {
                        @Override public void onReadyForSpeech(Bundle params) {}
                        @Override public void onBeginningOfSpeech() {}
                        @Override public void onRmsChanged(float rmsdB) {}
                        @Override public void onBufferReceived(byte[] buffer) {}
                        @Override public void onEndOfSpeech() {}

                        @Override
                        public void onError(int error) {
                            sttListening = false;
                            dispatchStt("sttError", "", sttErrorName(error));
                            dispatchStt("sttEnd", "", "");
                        }

                        @Override
                        public void onResults(Bundle results) {
                            sttListening = false;
                            String best = firstResult(results);
                            if (best != null && !best.isEmpty()) {
                                dispatchStt("sttResult", best, "");
                            }
                            dispatchStt("sttEnd", "", "");
                        }

                        @Override
                        public void onPartialResults(Bundle partialResults) {
                            String part = firstResult(partialResults);
                            if (part != null && !part.isEmpty()) {
                                dispatchStt("sttPartial", part, "");
                            }
                        }

                        @Override public void onEvent(int eventType, Bundle params) {}
                    });
                }
                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
                sttListening = true;
                speechRecognizer.startListening(intent);
            } catch (Exception e) {
                sttListening = false;
                dispatchStt("sttError", "", "STT_START_FAILED");
                dispatchStt("sttEnd", "", "");
            }
        });
        return true;
    }

    public void stopStt() {
        mainHandler.post(() -> {
            sttListening = false;
            if (speechRecognizer != null) {
                try {
                    speechRecognizer.stopListening();
                } catch (Exception ignored) {
                }
            }
        });
    }

    public void release() {
        released = true;
        ttsReady = false;
        shutdownTtsLocked();
        mainHandler.post(() -> {
            sttListening = false;
            if (speechRecognizer != null) {
                try { speechRecognizer.cancel(); } catch (Exception ignored) {}
                try { speechRecognizer.destroy(); } catch (Exception ignored) {}
                speechRecognizer = null;
            }
        });
    }

    private void shutdownTtsLocked() {
        TextToSpeech local = tts;
        tts = null;
        if (local != null) {
            try { local.stop(); } catch (Exception ignored) {}
            try { local.shutdown(); } catch (Exception ignored) {}
        }
    }

    private Voice resolveVoice(String exactName, String desiredGender) {
        synchronized (cachedChineseVoices) {
            if (cachedChineseVoices.isEmpty()) refreshVoiceCache();
            if (exactName != null && !exactName.isEmpty()) {
                for (Voice v : cachedChineseVoices) {
                    if (exactName.equals(v.getName())) return v;
                }
            }
            if (desiredGender != null && !desiredGender.isEmpty()) {
                for (Voice v : cachedChineseVoices) {
                    if (desiredGender.equalsIgnoreCase(inferGender(v.getName()))) {
                        return v;
                    }
                }
            }
            return cachedChineseVoices.isEmpty() ? null : cachedChineseVoices.get(0);
        }
    }

    static String inferGender(String voiceName) {
        if (voiceName == null) return "neutral";
        String n = voiceName.toLowerCase(Locale.ROOT);
        if (n.contains("male") && !n.contains("female")) return "M";
        if (n.contains("female") || n.contains("woman") || n.contains("girl")
                || n.contains("xiaoxiao") || n.contains("xiaoyi") || n.contains("tingting")
                || n.contains("meijia") || n.contains("sinji")) {
            return "F";
        }
        if (n.contains("man") || n.contains("boy") || n.contains("yunxi") || n.contains("yunyang")
                || n.contains("yunjian") || n.contains("kangkang")) {
            return "M";
        }
        return "neutral";
    }

    private static String firstResult(Bundle b) {
        if (b == null) return null;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return (list != null && !list.isEmpty()) ? list.get(0) : null;
    }

    private static String sttErrorName(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_AUDIO: return "ERROR_AUDIO";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "ERROR_PERMISSIONS";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "ERROR_NETWORK";
            case SpeechRecognizer.ERROR_NO_MATCH: return "ERROR_NO_MATCH";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "ERROR_SPEECH_TIMEOUT";
            default: return "ERROR_" + code;
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private void dispatchTts(String eventName, String utteranceId, String err) {
        if (released || callback == null) return;
        mainHandler.post(() -> {
            if (!released) callback.onTtsEvent(eventName, utteranceId, err);
        });
    }

    private void dispatchStt(String eventName, String text, String errCode) {
        if (released || callback == null) return;
        mainHandler.post(() -> {
            if (!released) callback.onSttEvent(eventName, text, errCode);
        });
    }
}
