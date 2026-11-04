package com.yuanxie;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;

public class RemoteSession extends android.app.Activity {

    private static final int REQ_RECORD_AUDIO = 1002;

    // ... existing fields omitted in this snippet

    private void startVoiceChat() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        if (voiceChat == null) {
            voiceChat = new VoiceChat(this, pcm -> {
                if (signal != null && signal.connected()) {
                    signal.sendBytes(VoiceChat.frame(pcm));
                }
            });
        }
        if (!voiceChat.startMic()) {
            Toast(this, "没有麦克风权限或录音初始化失败");
            return;
        }
        Toast(this, "正在说话…");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startVoiceChat();
            } else {
                Toast(this, "需要录音权限才能语音通话");
            }
        }
    }
}
