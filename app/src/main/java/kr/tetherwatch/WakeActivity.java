package kr.tetherwatch;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;

/**
 * 화면이 꺼져 있거나 잠금화면(드래그)이 떠 있을 때 화면을 켜고 잠금화면을 넘긴 뒤
 * 테더링 설정 화면을 연다. 보이는 내용은 없고 바로 닫힌다.
 * 비밀번호·패턴·지문 같은 보안 잠금이 걸려 있으면 넘길 수 없으므로 실패로 알린다.
 */
public class WakeActivity extends Activity {
    private boolean done;

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km == null || !km.isKeyguardLocked()) {
            openSettings();
            return;
        }
        if (km.isKeyguardSecure()) {
            fail("화면잠금(비밀번호/패턴/지문)이 걸려 있음");
            return;
        }
        km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override public void onDismissSucceeded() { openSettings(); }
            @Override public void onDismissError() { fail("잠금화면을 못 넘김"); }
            @Override public void onDismissCancelled() { fail("잠금화면 넘기기가 취소됨"); }
        });
        // 일부 기기는 드래그 잠금에서 응답이 없을 수 있어, 잠시 뒤에는 그냥 설정을 열어 본다.
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { openSettings(); }
        }, 3000);
    }

    private void openSettings() {
        if (done) return;
        done = true;
        Intent[] tries = {
                new Intent().setClassName(UsbTetherService.SETTINGS_PKG,
                        "com.android.settings.Settings$TetherSettingsActivity"),
                new Intent().setClassName(UsbTetherService.SETTINGS_PKG,
                        "com.android.settings.TetherSettings"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS),
        };
        for (Intent i : tries) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            try {
                startActivity(i);
                finish();
                return;
            } catch (Throwable ignored) {}
        }
        fail("테더링 설정 화면을 못 엶");
    }

    private void fail(String reason) {
        if (done) return;
        done = true;
        UsbTetherService.reportOpenFailed(reason);
        finish();
    }
}
