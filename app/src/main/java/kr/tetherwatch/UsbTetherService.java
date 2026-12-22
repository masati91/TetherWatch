package kr.tetherwatch;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/**
 * #USB켬 / #USB끔 문자를 받으면 설정 화면의 "USB 테더링" 스위치를 사람 대신 누른다.
 *
 * 안드로이드는 USB 테더링을 켜고 끄는 기능을 시스템 앱에만 열어 둬서, 일반 앱은 직접 켤 수 없다.
 * 그래서 접근성 기능으로 설정 화면을 열고 스위치를 누른다.
 * 휴대폰 설정 > 접근성 > 설치된 서비스에서 이 앱을 한 번 켜 줘야 동작한다.
 *
 * 순서: 화면 켜기 → 잠금화면 넘기기(WakeActivity) → 테더링 설정 열기
 *       → "USB 테더링" 항목 찾기 → 스위치 누르기 → 실제로 바뀌었는지 확인 → 답장 → 화면 정리
 */
public class UsbTetherService extends AccessibilityService {
    static final String SETTINGS_PKG = "com.android.settings";

    private static final long POLL_MS = 700;
    private static final long TIMEOUT_MS = 30_000;   // 스위치를 찾을 때까지
    private static final long VERIFY_MS = 15_000;    // 누른 뒤 실제로 바뀔 때까지
    private static final long DISABLED_MS = 5_000;   // 스위치가 회색일 때 풀리기를 기다리는 시간

    /** "USB 테더링" 항목 이름 (공백 없애고 소문자로 비교). */
    private static final String[] USB_LABELS = {"usb테더링", "usbtethering"};
    /** 테더링 화면으로 들어가는 메뉴 이름. "블루투스 테더링" 같은 스위치를 잘못 누르지 않도록 메뉴 이름만 둔다. */
    private static final String[] NAV_LABELS = {"핫스팟및테더링", "hotspotandtethering", "hotspot&tethering"};

    private static volatile UsbTetherService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Job job;
    private PowerManager.WakeLock screenLock;

    private static final class Job {
        final boolean wantOn;
        final String replyTo;
        final long start = SystemClock.elapsedRealtime();
        boolean screenWasOff;
        boolean sawSettings;
        long clickedAt;
        long disabledSince;
        int navClicks, scrolls;
        boolean confirmClicked;

        Job(boolean wantOn, String replyTo) {
            this.wantOn = wantOn;
            this.replyTo = replyTo;
        }
    }

    // ---- 바깥에서 부르는 곳 ----

    /**
     * 문자 명령 처리. 바로 답할 내용이 있으면 그 문장을, 작업을 시작했으면 null을 돌려준다
     * (null이면 결과 답장은 작업이 끝난 뒤 이 서비스가 보낸다).
     */
    static String request(Context c, final boolean wantOn, final String replyTo) {
        Boolean usb = StatusCollector.probeHotspot(c).usbOn();
        if (usb != null && usb == wantOn) {
            return "USB테더링 이미 " + (wantOn ? "켜져" : "꺼져") + " 있음 USB:" + StatusCollector.usbCableText(c);
        }
        final UsbTetherService s = instance;
        if (s == null) {
            return "USB테더링 " + verb(wantOn) + " 못함: 접근성 권한이 꺼져 있음 (앱 화면에서 켜 주세요)";
        }
        s.main.post(new Runnable() {
            @Override public void run() { s.begin(wantOn, replyTo); }
        });
        return null;
    }

    /** WakeActivity가 잠금화면이나 설정 화면 열기에 실패했을 때. */
    static void reportOpenFailed(final String reason) {
        final UsbTetherService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override public void run() { s.finishJob(false, reason); }
        });
    }

    /** 휴대폰 설정 > 접근성에서 이 앱이 켜져 있는지. */
    static boolean isEnabledInSettings(Context c) {
        String list = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (list == null) return false;
        ComponentName me = new ComponentName(c, UsbTetherService.class);
        for (String part : list.split(":")) {
            if (me.equals(ComponentName.unflattenFromString(part))) return true;
        }
        return false;
    }

    static boolean isRunning() {
        return instance != null;
    }

    // ---- 서비스 ----

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Prefs.log(this, "접근성 연결됨 (#USB켬·#USB끔 사용 가능)");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        stopAll();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopAll();
        super.onDestroy();
    }

    private void stopAll() {
        if (job != null) finishJob(false, "접근성 권한이 꺼짐");
        instance = null;
        main.removeCallbacksAndMessages(null);
        releaseScreen();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 이벤트를 기다리지 않고 짧은 간격으로 화면을 직접 살펴본다 (삼성 설정 화면에서 더 확실함).
    }

    @Override
    public void onInterrupt() {}

    // ---- 작업 ----

    private void begin(boolean wantOn, String replyTo) {
        if (job != null) {
            SmsSender.send(this, replyTo, "이전 USB 명령을 처리하는 중입니다. 1분 뒤 다시 보내세요");
            return;
        }
        Job j = new Job(wantOn, replyTo);
        job = j;
        PowerManager pm = getSystemService(PowerManager.class);
        j.screenWasOff = pm != null && !pm.isInteractive();
        wakeScreen(pm);
        Prefs.log(this, "USB테더링 " + verb(wantOn) + " 시작");
        try {
            startActivity(new Intent(this, WakeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
        } catch (Throwable t) {
            finishJob(false, "화면을 못 엶 " + t.getClass().getSimpleName());
            return;
        }
        main.postDelayed(poll, POLL_MS);
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            try {
                step();
            } catch (Throwable t) {
                finishJob(false, "오류 " + t.getClass().getSimpleName());
            }
        }
    };

    private void step() {
        Job j = job;
        if (j == null) return;
        long now = SystemClock.elapsedRealtime();

        // 이미 눌렀으면 실제 테더링 상태가 바뀌는지 기다린다.
        if (j.clickedAt > 0) {
            Boolean usb = StatusCollector.probeHotspot(this).usbOn();
            if (usb != null && usb == j.wantOn) {
                finishJob(true, null);
                return;
            }
            if (!j.confirmClicked) clickConfirm(j);
            if (now - j.clickedAt > VERIFY_MS) {
                finishJob(false, "스위치를 눌렀지만 상태가 안 바뀜");
                return;
            }
            main.postDelayed(poll, POLL_MS);
            return;
        }

        if (now - j.start > TIMEOUT_MS) {
            finishJob(false, j.sawSettings ? "설정에서 USB 테더링 항목을 못 찾음" : "설정 화면이 안 열림");
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null
                || !SETTINGS_PKG.contentEquals(root.getPackageName())) {
            main.postDelayed(poll, POLL_MS);
            return;
        }
        j.sawSettings = true;

        AccessibilityNodeInfo label = findLabel(root, USB_LABELS);
        if (label != null) {
            AccessibilityNodeInfo row = clickableAncestor(label);
            AccessibilityNodeInfo sw = findCheckable(row != null ? row : label.getParent());
            boolean enabled = label.isEnabled()
                    && (row == null || row.isEnabled())
                    && (sw == null || sw.isEnabled());
            if (!enabled) {
                // 화면이 막 열렸을 때 잠깐 회색일 수 있어서 바로 실패로 보지 않는다.
                if (j.disabledSince == 0) j.disabledSince = now;
                if (now - j.disabledSince < DISABLED_MS) {
                    main.postDelayed(poll, POLL_MS);
                    return;
                }
                finishJob(false, "스위치가 회색(노트북 꺼짐/USB 미연결?)");
                return;
            }
            if (sw != null && sw.isChecked() == j.wantOn) {
                // 화면은 이미 원하는 상태. 실제 상태가 따라오는지만 확인한다.
                j.clickedAt = now;
                main.postDelayed(poll, POLL_MS);
                return;
            }
            AccessibilityNodeInfo target = row != null ? row : sw;
            if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                finishJob(false, "스위치 누르기 실패");
                return;
            }
            Prefs.log(this, "USB 테더링 스위치 누름");
            j.clickedAt = now;
            main.postDelayed(poll, 1500);
            return;
        }

        // 테더링 화면이 아니면 "핫스팟 및 테더링" 메뉴로 들어가거나, 아래로 내려서 찾는다.
        if (j.navClicks < 3) {
            AccessibilityNodeInfo nav = findLabel(root, NAV_LABELS);
            AccessibilityNodeInfo navRow = nav == null ? null : clickableAncestor(nav);
            if (navRow != null && navRow.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                j.navClicks++;
                main.postDelayed(poll, 1200);
                return;
            }
        }
        if (j.scrolls < 6) {
            AccessibilityNodeInfo sc = findScrollable(root);
            if (sc != null && sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                j.scrolls++;
                main.postDelayed(poll, 800);
                return;
            }
        }
        main.postDelayed(poll, POLL_MS);
    }

    /** 누른 뒤 "확인" 같은 안내창이 뜨면 한 번만 누른다. */
    private void clickConfirm(Job j) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        String[] words = j.wantOn
                ? new String[]{"확인", "ok", "켜기", "사용", "예", "yes"}
                : new String[]{"확인", "ok", "끄기", "예", "yes"};
        AccessibilityNodeInfo b = findButton(root, words, 0);
        if (b != null && b.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            j.confirmClicked = true;
            Prefs.log(this, "안내창 '" + b.getText() + "' 누름");
        }
    }

    private void finishJob(boolean ok, String reason) {
        final Job j = job;
        if (j == null) return;
        job = null;
        main.removeCallbacks(poll);

        String msg = ok
                ? "USB테더링 " + (j.wantOn ? "켜짐" : "꺼짐") + " (원격 완료)"
                : "USB테더링 " + verb(j.wantOn) + " 실패: " + reason + " USB:" + StatusCollector.usbCableText(this);
        if (ok && !j.wantOn) {
            // 일부러 끈 것이므로 [핫스팟꺼짐] 자동 알림을 보내지 않게 한다.
            Prefs.sp(this).edit().putBoolean(MonitorService.PREF_OFF_BY_COMMAND, true).apply();
        }
        Prefs.log(this, msg);
        SmsSender.send(this, j.replyTo, msg);

        // 화면 정리: 원래 꺼져 있었으면 다시 잠그고, 켜져 있었으면 홈 화면으로.
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                releaseScreen();
                if (j.screenWasOff && Build.VERSION.SDK_INT >= 28) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                } else {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
            }
        }, 1000);
    }

    // ---- 화면 켜기 ----

    @SuppressWarnings("deprecation")
    private void wakeScreen(PowerManager pm) {
        if (pm == null) return;
        try {
            releaseScreen();
            screenLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP, "tetherwatch:usb");
            screenLock.setReferenceCounted(false);
            screenLock.acquire(TIMEOUT_MS + VERIFY_MS + 10_000);
        } catch (Throwable ignored) {}
    }

    private void releaseScreen() {
        try {
            if (screenLock != null && screenLock.isHeld()) screenLock.release();
        } catch (Throwable ignored) {}
        screenLock = null;
    }

    // ---- 화면 요소 찾기 ----

    private static String norm(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    /** 글자가 정확히 같은 요소를 먼저, 없으면 그 글자를 포함하는 가장 짧은 요소를 찾는다. */
    private static AccessibilityNodeInfo findLabel(AccessibilityNodeInfo root, String[] labels) {
        AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[1];
        int[] bestLen = {Integer.MAX_VALUE};
        searchLabel(root, labels, best, bestLen, 0);
        return best[0];
    }

    private static void searchLabel(AccessibilityNodeInfo n, String[] labels,
                                    AccessibilityNodeInfo[] best, int[] bestLen, int depth) {
        if (n == null || depth > 40) return;
        String t = norm(n.getText());
        if (!t.isEmpty()) {
            for (String l : labels) {
                if (t.contains(l)) {
                    int len = t.equals(l) ? 0 : t.length();
                    if (len < bestLen[0]) {
                        bestLen[0] = len;
                        best[0] = n;
                    }
                }
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            searchLabel(n.getChild(i), labels, best, bestLen, depth + 1);
        }
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isClickable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    private static AccessibilityNodeInfo findCheckable(AccessibilityNodeInfo n) {
        return findCheckable(n, 0);
    }

    private static AccessibilityNodeInfo findCheckable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 6) return null;
        CharSequence cls = n.getClassName();
        if (n.isCheckable() || (cls != null && cls.toString().contains("Switch"))) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findCheckable(n.getChild(i), depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findScrollable(AccessibilityNodeInfo n) {
        return findScrollable(n, 0);
    }

    private static AccessibilityNodeInfo findScrollable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 30) return null;
        if (n.isScrollable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findScrollable(n.getChild(i), depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findButton(AccessibilityNodeInfo n, String[] words, int depth) {
        if (n == null || depth > 30) return null;
        CharSequence cls = n.getClassName();
        if (n.isClickable() && cls != null && cls.toString().contains("Button")) {
            String t = norm(n.getText());
            for (String w : words) if (t.equals(w)) return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findButton(n.getChild(i), words, depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    private static String verb(boolean on) {
        return on ? "켜기" : "끄기";
    }
}
