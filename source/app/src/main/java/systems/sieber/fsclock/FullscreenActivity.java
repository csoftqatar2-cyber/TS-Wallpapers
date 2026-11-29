package systems.sieber.fsclock;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.BatteryManager;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Animation;
import android.view.animation.AnimationUtils;
import android.widget.Toast;

import com.google.android.material.floatingactionbutton.FloatingActionButton;

public class FullscreenActivity extends AppCompatActivity {

    private final FullscreenActivity me = this;

    // FSE: chosen on the activation screen — run the app in a fixed-size window
    // for head-unit panels whose real resolution differs from what Android reports.
    static final String PREF_FSE_SCREEN = "fse-1920x720";
    static final int FSE_SCREEN_WIDTH = 1920;
    static final int FSE_SCREEN_HEIGHT = 720;

    SharedPreferences mSharedPref;

    UiModeManager uiModeManager;

    private static final int UI_ANIMATION_DELAY = 300;
    private final Handler mHideHandler = new Handler();

    private FsClockView mContentView;
    private View mControlsView;
    private FloatingActionButton mFabSettings;
    private View mUpdateBadge;
    /** 212 only: the phone-upload QR button beside the gear, and the card it opens. */
    private FloatingActionButton mFabUploadQr;
    private PhoneUploadPopup mUploadPopup;

    private final Runnable mHidePart2Runnable = new Runnable() {
        @SuppressLint("InlinedApi")
        @Override
        public void run() {
            mContentView.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LOW_PROFILE
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    };
    /** How long the gear stays on screen after a tap before fading itself out. */
    private static final int CONTROLS_LINGER = 5000;
    private static final int CONTROLS_FADE = 600;

    private final Runnable mShowPart2Runnable = new Runnable() {
        @Override
        public void run() {
            ActionBar actionBar = getSupportActionBar();
            if(actionBar != null) {
                actionBar.show();
            }
            showControls();
        }
    };

    /**
     * The gear is a visitor, not furniture.
     *
     * It used to sit there permanently at 25% alpha over a translucent white circle, which made
     * it invisible on a light wallpaper and a smudge on a dark one — the worst of both. Now it
     * arrives solid gold when you touch the screen, and takes itself away after five seconds so
     * the wallpaper is left alone. This is a wallpaper screen; nothing should be on it forever.
     */
    private final Runnable mFadeControlsRunnable = new Runnable() {
        @Override
        public void run() {
            if(mControlsView == null) return;
            // The QR card is open: its button is how it closes, so the gear row stays.
            // Checked again a linger later, so the row still fades once the card is closed.
            if(mUploadPopup != null && mUploadPopup.isOpen()) {
                mHideHandler.postDelayed(this, CONTROLS_LINGER);
                return;
            }
            mControlsView.animate().alpha(0f).setDuration(CONTROLS_FADE)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            mControlsView.setVisibility(View.GONE);
                        }
                    }).start();
        }
    };

    private void showControls() {
        if(mControlsView == null) return;
        mHideHandler.removeCallbacks(mFadeControlsRunnable);
        mControlsView.animate().cancel();
        mControlsView.setAlpha(1f);
        mControlsView.setVisibility(View.VISIBLE);
        mHideHandler.postDelayed(mFadeControlsRunnable, CONTROLS_LINGER);
    }

    private void hideControls() {
        if(mControlsView == null) return;
        mHideHandler.removeCallbacks(mFadeControlsRunnable);
        mControlsView.animate().cancel();
        mControlsView.setVisibility(View.GONE);
        // Reset, or the next show() would fade in from whatever the interrupted animation left.
        mControlsView.setAlpha(1f);
    }
    private boolean mVisible;
    private boolean mClockHidden = false;
    private final Runnable mHideRunnable = new Runnable() {
        @Override
        public void run() {
            hide();
        }
    };

    ActivityResultLauncher<Intent> settingsActivityResultLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            new ActivityResultCallback<ActivityResult>() {
                @Override
                public void onActivityResult(ActivityResult result) {
                    if(result.getResultCode() == Activity.RESULT_OK) {
                        // The operating mode is decided in onCreate, which does not run again on
                        // the way back from Settings — so switching mode there used to write the
                        // pref and change nothing until the app was killed and reopened.
                        if(OperatingMode.isHandoff(mSharedPref) && new WallpaperRepo(FullscreenActivity.this).isActive()) {
                            startHere(new Intent(FullscreenActivity.this, LeopardPickerActivity.class));
                            finish();
                            return;
                        }
                        // Same for FSE: the window size is applied at create time, so a toggle
                        // has to be re-applied by hand here.
                        applyFseScreenSize();
                        mContentView.loadSettings();
                    }
                }
            });

    @Override
    protected void attachBaseContext(Context newBase) {
        // Follow the in-app language switch, not just the head unit's system locale.
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // In Leopard this activity has nothing to draw — Android owns the wallpaper and there
        // is no clock. Launching straight into the picker is the only honest thing to do: the
        // app is a tool you open, use for fifteen seconds, and close.
        //
        // Not before activation, though. The activation overlay is baked into this screen, so
        // skipping to the picker on an unactivated device would hand a technician a wallpaper
        // library with no way to enter the serial.
        mSharedPref = getSharedPreferences(SettingsActivity.SHARED_PREF_DOMAIN, Context.MODE_PRIVATE);

        // Before anything is drawn or handed off: an activated car whose mode nobody has ever
        // chosen answers that question first. It has to come before the Leopard/Lynkco redirect
        // below, or a car migrated onto the wrong mode would sail past the gate into a picker
        // it should not be in. See ModeConfirmActivity for why the gate exists at all.
        Intent gated = routeFor(this, mSharedPref);
        if(gated != null) {
            startHere(gated);
            finish();
            return;
        }

        // Others, FSE, GWM and Jetour all draw the library themselves, so none of them may reach
        // the slideshow before it is on the car. Activation and the mode gate each route into the
        // download screen already; this is what makes it mandatory rather than merely usual — a
        // car that arrives by any other route (a plain launch, a restart in the middle of the
        // first download, an update landing on a car that never finished one) is held the same
        // way. Without it the slideshow starts on an empty library and downloads underneath
        // itself, which is what the workshop saw as the screen freezing.


        setContentView(R.layout.activity_fullscreen);
        uiModeManager = (UiModeManager) getSystemService(UI_MODE_SERVICE);

        // find views
        mControlsView = findViewById(R.id.linearLayoutControls);
        mFabSettings = findViewById(R.id.fabSettings);
        mUpdateBadge = findViewById(R.id.viewUpdateBadge);
        mContentView = findViewById(R.id.fsClockViewFullscreen);
        mContentView.mActivity = this;
        mFabUploadQr = findViewById(R.id.fabUploadQr);
        mUploadPopup = new PhoneUploadPopup(this, new PhoneUploadPopup.Listener() {
            @Override
            public void onUploaded(String lastSavedPath, int count) {
                // Same ending as the Settings QR: straight into the framing editor.
                openFitEditorAfterUpload(lastSavedPath);
            }
        });
        mFabUploadQr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                mUploadPopup.toggle();
                // Keep the row up while the card is open; restart the linger once it closes.
                showControls();
            }
        });
        PhoneUploadPopup.pressFeedback(mFabUploadQr);

        // register actions
        mFabSettings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openSettings(view);
            }
        });
        if(uiModeManager.getCurrentModeType() != Configuration.UI_MODE_TYPE_TELEVISION) {
            // we do not enable the onTouch event on TVs because this intersects with the onKeyDown event
            // single tap = toggle settings button, horizontal swipe = change wallpaper
            final GestureDetector gestureDetector = new GestureDetector(this,
                    new GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public boolean onSingleTapConfirmed(MotionEvent e) {
                            // in adjust mode a tap saves the wallpaper position and exits
                            if(mContentView.isAdjustMode()) {
                                mContentView.exitAdjustModeAndSave();
                                mClockHidden = false;
                                show();
                                return true;
                            }
                            // single tap hides the clock (pure wallpaper); tap again brings it back
                            mClockHidden = !mClockHidden;
                            mContentView.setClockHidden(mClockHidden);
                            if(mClockHidden) hide(); else show();
                            mContentView.resetNotificationCount();
                            return true;
                        }
                        @Override
                        public void onLongPress(MotionEvent e) {
                            // long press starts wallpaper "adjust position" mode — in both the
                            // normal (general) screen and the FSE screen; Leopard never reaches
                            // this activity, so no mode check beyond "not already adjusting".
                            if(!mContentView.isAdjustMode()) {
                                mContentView.enterAdjustMode();
                                mClockHidden = true;
                                hide();
                            }
                        }
                        @Override
                        public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                            // while adjusting, a drag pans the current wallpaper (distanceX/Y are
                            // the negated finger movement, so flip the sign to follow the finger)
                            if(mContentView.isAdjustMode()) {
                                mContentView.panWallpaper(-distanceX, -distanceY);
                                return true;
                            }
                            return false;
                        }
                        @Override
                        public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                            if(e1 == null || e2 == null) return false;
                            // don't switch wallpapers while repositioning one
                            if(mContentView.isAdjustMode()) return true;
                            float dx = e2.getX() - e1.getX();
                            float dy = e2.getY() - e1.getY();
                            if(Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 120 && Math.abs(velocityX) > 200) {
                                // ByUser: a swipe is also the moment somebody is asking "where
                                // is the picture I just sent?" — see FsClockView.refreshOnSwipe.
                                if(dx < 0) mContentView.nextWallpaperByUser();
                                else mContentView.prevWallpaperByUser();
                                return true;
                            }
                            return false;
                        }
                    });
            mContentView.setClickable(true);
            mContentView.setOnTouchListener(new View.OnTouchListener() {
                // True between the second finger landing and the first finger lifting, in
                // adjust mode only.
                private boolean mPinching = false;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    // Adjust mode: two fingers zoom the wallpaper. Measured from the pointers
                    // directly rather than with ScaleGestureDetector, for the reason given in
                    // FitPreviewView: its minimum span comes from the panel's self-reported dpi,
                    // and on head units that report a wild one the pinch never begins at all.
                    switch(event.getActionMasked()) {
                        case MotionEvent.ACTION_POINTER_DOWN:
                            mPinching = event.getPointerCount() >= 2
                                    && mContentView.beginPinchWallpaper(
                                            midX(event), midY(event), span(event));
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if(mPinching) {
                                // Not handed to the gesture detector: its two-finger scroll
                                // would pan the picture a second time on top of the pinch.
                                if(event.getPointerCount() >= 2) {
                                    mContentView.pinchWallpaper(midX(event), midY(event), span(event));
                                }
                                return true;
                            }
                            break;
                        case MotionEvent.ACTION_POINTER_UP:
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if(mPinching) {
                                mPinching = false;
                                mContentView.endPinchWallpaper();
                            }
                            break;
                    }
                    // Everything else still reaches the detector. The pointer down/up events
                    // matter: it re-anchors its scroll on the finger left behind, so going back
                    // to one finger after a pinch pans on from there instead of jumping, and the
                    // second finger cancels the long press and the tap — lifting after a pinch
                    // does not count as the tap that saves and leaves adjust mode.
                    return gestureDetector.onTouchEvent(event);
                }

                private float span(MotionEvent e) {
                    return (float) Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
                }
                private float midX(MotionEvent e) { return (e.getX(0) + e.getX(1)) / 2f; }
                private float midY(MotionEvent e) { return (e.getY(0) + e.getY(1)) / 2f; }
            });
        }

        // apply the insets as a margin to the view, so that elements at the bottom
        // of the ScrollView do not get hidden behind the navigation bar
        ViewCompat.setOnApplyWindowInsetsListener(mControlsView, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            mlp.leftMargin = insets.left;
            mlp.rightMargin = insets.right;
            mlp.topMargin = insets.top;
            mlp.bottomMargin = insets.bottom;
            // 212 only: the car's own bottom bar never hides and is never reported to us.
            if(OperatingMode.isCar212(mSharedPref)) {
                mlp.bottomMargin = car212BottomClearance(windowInsets, insets.bottom);
            }
            // The QR card centres itself in the room above the bar, not behind it.
            if(mUploadPopup != null) mUploadPopup.setBottomClearance(mlp.bottomMargin);
            v.setLayoutParams(mlp);
            // Return CONSUMED if you don't want the window insets to keep passing down to descendant views.
            return WindowInsetsCompat.CONSUMED;
        });

        // apply own background color to navigation bar - especially for Samsung One UI, which displays a white navbar by default
        int colorBack = Color.argb(0xff,
                mSharedPref.getInt("color-red-back", 0),
                mSharedPref.getInt("color-green-back", 0),
                mSharedPref.getInt("color-blue-back", 0)
        );
        if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setNavigationBarColor(colorBack);
        }

        // stretch activity over the entire screen, even under the status bar with notch or cutout
        if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        }
        if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        // force the fixed FSE screen size when it was selected at activation time
        applyFseScreenSize();

        // initial event state update
        mContentView.updateEventView();

        // Location and "display over other apps", asked for here on an activated car rather
        // than on a Settings visit nobody makes on a passenger screen. No-op when both are held
        // (the installer pre-grants them) or while the activation card is still up.
        StartupPermissions.requestIfMissing(this);
    }

    /**
     * Minimum height of car 212's own bottom bar, measured on the car (2026-11-18): a vendor
     * NavigationBar window at [0,588][1920,720] on a 1920x720 panel, density 160 — 132 px = 132 dp.
     * Rounded up so the gear clears the bar's top edge with a little room.
     */
    private static final int CAR212_BAR_DP = 140;

    /**
     * How far above the bottom edge the gear has to sit in 212 mode.
     *
     * On that car the bar is always drawn, but this window is laid out with
     * FLAG_LAYOUT_NO_LIMITS and the hide-navigation flags, so Android reports a bottom inset of
     * 0 and the gear (bottom-left, 16 dp up) landed underneath the bar where it could not be
     * tapped. So every source is asked — the visible system-bar inset, the stable inset that
     * ignores visibility, the platform's navigation_bar_height — and the measured bar height is
     * the floor. Only 212 mode calls this; every other car keeps the plain inset it always had.
     */
    private int car212BottomClearance(WindowInsetsCompat windowInsets, int visibleBottom) {
        int bottom = Math.max(0, visibleBottom);
        try {
            Insets stable = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars());
            bottom = Math.max(bottom, stable.bottom);
        } catch(Throwable ignored) { }
        try {
            int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            if(id > 0) bottom = Math.max(bottom, getResources().getDimensionPixelSize(id));
        } catch(Throwable ignored) { }
        float density = getResources().getDisplayMetrics().density;
        bottom = Math.max(bottom, Math.round(CAR212_BAR_DP * density));
        // Never more than a third of the screen, whatever a confused source reports.
        int screenH = getResources().getDisplayMetrics().heightPixels;
        if(screenH > 0) bottom = Math.min(bottom, screenH / 3);
        return bottom;
    }

    @Override
    public void onPause() {
        super.onPause();

        // stop the clock
        mContentView.pause();

        // Leaving the screen closes the QR card and its server, as leaving Settings does.
        if(mUploadPopup != null) mUploadPopup.closeNow();

        // unregister receiver
        unregisterReceiver(this.mBatInfoReceiver);
    }

    @Override
    public void onResume() {
        super.onResume();

        // init battery info
        registerReceiver(this.mBatInfoReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

        // start the clock
        mClockHidden = false;
        mContentView.resume();
        mContentView.resetNotificationCount();
        incrementStartedCounter();
        // ad/review popup removed for the TS WALLPAPERS resell build

        // check for an app update on every open; show a red dot next to the
        // settings button when a newer version is published on Supabase
        checkForUpdateBadge();

        // The mode may have changed in Settings (into or out of 212): re-run the insets
        // listener so the gear's bottom clearance follows it.
        if(mControlsView != null) ViewCompat.requestApplyInsets(mControlsView);
        updateUploadQrButton();

        // show TV keys info
        if(uiModeManager.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
            int tvHintShown = mSharedPref.getInt("tv-hint-shown", 0);
            if(tvHintShown == 0) {
                // increment counter
                SharedPreferences.Editor editor = mSharedPref.edit();
                editor.putInt("tv-hint-shown", tvHintShown + 1);
                editor.apply();
                // show info
                Toast.makeText(this, getString(R.string.tv_settings_note), Toast.LENGTH_LONG).show();
            }
        }

        // re-apply the FSE fixed screen size (the toggle may have changed in settings)
        applyFseScreenSize();

        // the "force landscape" option was removed — always follow the device orientation
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);

        // enter fullscreen mode (again)
        if(mSharedPref.getBoolean("opened-settings", false) || mSharedPref.getBoolean("purchased-settings", false)) {
            hide();
        } else {
            show();
            Animation animation = AnimationUtils.loadAnimation(getApplicationContext(), R.anim.settings_blink);
            mFabSettings.startAnimation(animation);
        }
    }

    private final BroadcastReceiver mBatInfoReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctxt, Intent intent) {
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
            mContentView.updateBattery(plugged, level);
        }
    };

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean handled = false;
        switch(keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SETTINGS:
                openSettings(null);
                handled = true; break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                mContentView.prevWallpaperByUser();
                handled = true; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                mContentView.nextWallpaperByUser();
                handled = true; break;
        }
        return handled || super.onKeyDown(keyCode, event);
    }

    @Override
    public void onRequestPermissionsResult(int callbackId, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(callbackId, permissions, grantResults);
        // The startup location ask was answered: the overlay ask follows it, never beside it.
        StartupPermissions.onRequestPermissionsResult(this, callbackId);
        int i = 0;
        for(String p : permissions) {
            if(p.equals(Manifest.permission.READ_CALENDAR)) {
                if(grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                    mContentView.updateEventView();
                }
            }
            i++;
        }
    }

    private void toggle() {
        if(mVisible) {
            hide();
        } else {
            show();
        }
    }

    private void hide() {
        // Hide UI first
        ActionBar actionBar = getSupportActionBar();
        if(actionBar != null) {
            actionBar.hide();
        }
        hideControls();
        mVisible = false;

        // Schedule a runnable to remove the status and navigation bar after a delay
        mHideHandler.removeCallbacks(mShowPart2Runnable);
        mHideHandler.postDelayed(mHidePart2Runnable, UI_ANIMATION_DELAY);
    }

    @SuppressLint("InlinedApi")
    private void show() {
        // Show the system bar
        mContentView.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        mVisible = true;

        // Schedule a runnable to display UI elements after a delay
        mHideHandler.removeCallbacks(mHidePart2Runnable);
        mHideHandler.postDelayed(mShowPart2Runnable, UI_ANIMATION_DELAY);
    }

    private void delayedHide(int delayMillis) {
        mHideHandler.removeCallbacks(mHideRunnable);
        mHideHandler.postDelayed(mHideRunnable, delayMillis);
    }

    /**
     * The QR button sits beside the gear in every mode that reaches this screen (Others, FSE,
     * GWM, Jetour, 212), on an activated car only. The hand-off modes (Leopard, Denza, ICAR 03T,
     * Haval, Lynk &amp; Co) are routed to LeopardPickerActivity, which has its own phone pane, and
     * never see this gear; the check below is only a guard. Re-checked on every resume: the mode
     * and the activation can change in Settings.
     */
    private void updateUploadQrButton() {
        if(mFabUploadQr == null) return;
        // The clock view's own repo: no second playlist scan on every resume.
        WallpaperRepo repo = mContentView != null ? mContentView.mWallpaperRepo : null;
        boolean want = !OperatingMode.isHandoff(mSharedPref) && repo != null && repo.isActive();
        mFabUploadQr.setVisibility(want ? View.VISIBLE : View.GONE);
        if(!want && mUploadPopup != null) mUploadPopup.closeNow();
    }

    /** The picture the fit editor was opened on after a phone upload from the QR card. */
    private String mUploadedEditUrl;

    private final ActivityResultLauncher<Intent> fitEditorLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            new ActivityResultCallback<ActivityResult>() {
                @Override
                public void onActivityResult(ActivityResult result) {
                    // Done or back, the file is on the car: put the slideshow on it, the way
                    // Settings' revealWallpaper does, so the person who sent it sees it now.
                    String url = mUploadedEditUrl;
                    mUploadedEditUrl = null;
                    if(url == null) return;
                    WallpaperRepo repo = new WallpaperRepo(FullscreenActivity.this);
                    repo.load();
                    repo.jumpTo(url);   // saves the position the clock screen restores
                    mContentView.loadSettings();
                }
            });

    private void openFitEditorAfterUpload(String path) {
        if(path == null || isFinishing() || isDestroyed()) return;
        int w, h;
        if(mSharedPref.getBoolean(PREF_FSE_SCREEN, false)) {
            w = FSE_SCREEN_WIDTH; h = FSE_SCREEN_HEIGHT;
        } else {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            w = dm.widthPixels; h = dm.heightPixels;
            if(w < h) { int t = w; w = h; h = t; }   // the clock screen is always landscape
        }
        mUploadedEditUrl = path;
        try {
            fitEditorLauncher.launch(FitEditorActivity.intent(this, path, w, h));
        } catch(Exception e) {
            // No editor for some reason: still show the picture that arrived.
            mUploadedEditUrl = null;
            WallpaperRepo repo = new WallpaperRepo(this);
            repo.load();
            repo.jumpTo(path);
            mContentView.loadSettings();
        }
    }

    @Override
    public void onBackPressed() {
        if(mUploadPopup != null && mUploadPopup.isOpen()) {
            mUploadPopup.close();
            showControls();
            return;
        }
        super.onBackPressed();
    }

    public void openSettings(View v) {
        if(mUploadPopup != null) mUploadPopup.closeNow();
        Intent i = new Intent(this, SettingsActivity.class);
        settingsActivityResultLauncher.launch(i);
    }

    /** Resize the activity window to the fixed FSE resolution (1920x720) if the
     *  FSE checkbox was ticked on the activation screen; otherwise keep fullscreen.
     *  FLAG_LAYOUT_NO_LIMITS is already set in onCreate, so the window may extend
     *  beyond what the system reports as the display size. */
    void applyFseScreenSize() {
        if(mSharedPref.getBoolean(PREF_FSE_SCREEN, false)) {
            getWindow().setLayout(FSE_SCREEN_WIDTH, FSE_SCREEN_HEIGHT);
            getWindow().setGravity(Gravity.TOP | Gravity.START);
        } else {
            getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
    }

    /** Silently ask Supabase for a newer version and toggle the red update dot. */
    private void checkForUpdateBadge() {
        if(mUpdateBadge == null) return;
        new UpdateManager(this).checkForUpdate(new UpdateManager.UpdateCheckListener() {
            @Override
            public void onUpdateAvailable(int versionCode, String versionName, String apkUrl, String changelog) {
                if(mUpdateBadge != null) mUpdateBadge.setVisibility(View.VISIBLE);
            }
            @Override
            public void onNoUpdate() {
                if(mUpdateBadge != null) mUpdateBadge.setVisibility(View.GONE);
            }
            @Override
            public void onError(String message) {
                // network/error: keep whatever state we had, don't flash the dot
            }
        });
    }

    private void incrementStartedCounter() {
        int oldStartedValue = mSharedPref.getInt("started", 0);
        SharedPreferences.Editor editor = mSharedPref.edit();
        editor.putInt("started", oldStartedValue+1);
        editor.apply();
    }
    private void showDialogReview() {
        if(mSharedPref.getInt("started", 0) % 14 == 0
                && mSharedPref.getInt("ad-other-apps-shown", 0) < 1) {
            // increment counter
            SharedPreferences.Editor editor = mSharedPref.edit();
            editor.putInt("ad-other-apps-shown", mSharedPref.getInt("ad-other-apps-shown", 0)+1);
            editor.apply();

            // show ad "other apps"
            final Dialog ad = new Dialog(this);
            ad.requestWindowFeature(Window.FEATURE_NO_TITLE);
            ad.setContentView(R.layout.dialog_review);
            ad.setCancelable(true);
            ad.findViewById(R.id.buttonReviewNow).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openPlayStore(me, getPackageName());
                    ad.hide();
                }
            });
            ad.findViewById(R.id.linearLayoutRateStars).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openPlayStore(me, getPackageName());
                    ad.hide();
                }
            });
            ad.show();
        }
    }
    static void openPlayStore(Activity activity, String appId) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + appId)));
        } catch (android.content.ActivityNotFoundException ignored) {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + appId)));
        }
    }

    /**
     * Start one of our own activities WITHOUT letting it jump to another screen.
     *
     * <p>This app hands off between activities and finishes the one behind. On a unit with more
     * than one display that handover is where it moves: a task with no display named for it goes
     * to the default one, so an app opened on a passenger panel - or inside the THABTHABA
     * dashboard, which renders it on a virtual display of its own - visibly flashed onto the main
     * screen for a moment before being carried back. Recorded off a real car: the picker filled
     * the main panel for about a second on every launch.
     *
     * <p>Naming the display we are already on keeps the whole app where it was opened. Naming a
     * display is a privilege the system can refuse, so the hint is dropped rather than taking the
     * app down with it.
     */
    void startHere(Intent intent) {
        android.os.Bundle opts = null;
        try {
            android.view.Display d = (android.os.Build.VERSION.SDK_INT >= 30)
                    ? getDisplay() : getWindowManager().getDefaultDisplay();
            if(d != null && d.getDisplayId() >= 0) {
                opts = android.app.ActivityOptions.makeBasic()
                        .setLaunchDisplayId(d.getDisplayId()).toBundle();
            }
        } catch(Throwable t) {
            opts = null;
        }
        try {
            startActivity(intent, opts);
        } catch(SecurityException e) {
            startActivity(intent);
        }
    }
    /**
     * The one place that decides which screen this app owes the customer.
     *
     * <p>Returns the screen to go to, or null to stay on this one - which is not "nothing to do":
     * this activity carries the activation overlay, so null is what an unactivated car gets, and
     * it is the gate.
     *
     * <p>Extracted because there are now two ways in. {@link LeopardEntryActivity} is the door the
     * THABTHABA dashboard uses, and it asks THIS method rather than repeating the decision. A
     * second copy of a licence check is a second place for it to be forgotten, and the whole point
     * of the second door is that it changes where a window lands, never who is allowed through.
     *
     * <p>Order matters and is the original order: the mode question comes before the Leopard
     * redirect, or a car migrated onto the wrong mode sails into a picker it should not be in.
     */
    static Intent routeFor(Activity a, SharedPreferences sp) {
        if(ModeConfirmActivity.isPending(a, sp)) {
            return new Intent(a, ModeConfirmActivity.class);
        }
        if(OperatingMode.isHandoff(sp) && new WallpaperRepo(a).isActive()) {
            return new Intent(a, LeopardPickerActivity.class);
        }
        if(WallpaperDownloadActivity.isPending(a, sp)) {
            return new Intent(a, WallpaperDownloadActivity.class);
        }
        return null;
    }
}
