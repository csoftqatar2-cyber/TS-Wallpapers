package systems.sieber.fsclock;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Bitmap;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * The "upload a picture from a phone" QR, opened straight from the clock screen (every mode that
 * shows the gear; the hand-off modes never reach that screen).
 *
 * Pictures are added often, and the only way to the QR used to be Settings →
 * Wallpapers → upload from phone. This is the same thing one tap away: the QR button beside the
 * gear opens a card holding the real code; tapping the button again, the scrim around the card,
 * or Back closes it.
 *
 * Server and token are NOT re-implemented here: {@link UploadServer#startNew} is the same call
 * Settings makes (BaseSettingsActivity.onClickPairPhone), with the same per-start token, and the
 * lifecycle mirrors that dialog exactly — a fresh server on every open, stopped whenever the card
 * closes (Settings stops it in its dialog's onDismiss), stopped when a file has arrived (Settings
 * dismisses its dialog then), and the same "pair_no_wifi" answer when there is no LAN address.
 */
class PhoneUploadPopup {

    /** Called on the UI thread with the last file of an upload, after the card has closed. */
    interface Listener {
        void onUploaded(String lastSavedPath, int count);
    }

    private static final int ANIM_MS = 220;
    private static final float CARD_FROM_SCALE = 0.92f;

    private final Activity mActivity;
    private final View mOverlay;
    private final View mCard;
    private final ImageView mQr;
    private final TextView mHint;
    private final TextView mUrl;
    private final TextView mStatus;
    private final View mRefresh;
    private final Listener mListener;

    private UploadServer mServer;
    private String mShownUrl;
    private boolean mOpen;

    PhoneUploadPopup(Activity activity, Listener listener) {
        mActivity = activity;
        mListener = listener;
        mOverlay = activity.findViewById(R.id.qrUploadOverlay);
        mCard = activity.findViewById(R.id.qrUploadCard);
        mQr = activity.findViewById(R.id.qrUploadImage);
        mHint = activity.findViewById(R.id.qrUploadHint);
        mUrl = activity.findViewById(R.id.qrUploadUrl);
        mStatus = activity.findViewById(R.id.qrUploadStatus);
        mRefresh = activity.findViewById(R.id.qrUploadRefresh);

        // Outside the card = close. The card swallows its own taps (clickable in XML).
        mOverlay.setOnClickListener(v -> close());
        mRefresh.setOnClickListener(v -> refresh());
        pressFeedback(mRefresh);
    }

    boolean isOpen() {
        return mOpen;
    }

    void toggle() {
        if(mOpen) close(); else open();
    }

    /** Bottom room the card's centring should leave free (the 212 bar), in px. */
    void setBottomClearance(int px) {
        mOverlay.setPadding(0, 0, 0, Math.max(0, px));
    }

    void open() {
        if(mOpen) return;
        mOpen = true;
        startServerAndBind();

        mOverlay.animate().cancel();
        mCard.animate().cancel();
        mOverlay.setAlpha(0f);
        mCard.setScaleX(CARD_FROM_SCALE);
        mCard.setScaleY(CARD_FROM_SCALE);
        mOverlay.setVisibility(View.VISIBLE);
        DecelerateInterpolator in = new DecelerateInterpolator(1.5f);
        mOverlay.animate().alpha(1f).setDuration(ANIM_MS).setInterpolator(in).start();
        mCard.animate().scaleX(1f).scaleY(1f).setDuration(ANIM_MS).setInterpolator(in).start();
    }

    void close() {
        if(!mOpen) return;
        mOpen = false;
        stopServer();   // what Settings' onDismiss does

        mOverlay.animate().cancel();
        mCard.animate().cancel();
        AccelerateInterpolator out = new AccelerateInterpolator(1.2f);
        mCard.animate().scaleX(CARD_FROM_SCALE).scaleY(CARD_FROM_SCALE)
                .setDuration(ANIM_MS).setInterpolator(out).start();
        mOverlay.animate().alpha(0f).setDuration(ANIM_MS).setInterpolator(out)
                .withEndAction(() -> {
                    // A re-open during the fade has already taken the overlay back.
                    if(!mOpen) mOverlay.setVisibility(View.GONE);
                }).start();
    }

    /** No animation: the activity is leaving the screen. */
    void closeNow() {
        mOpen = false;
        stopServer();
        mOverlay.animate().cancel();
        mCard.animate().cancel();
        mOverlay.setVisibility(View.GONE);
        mOverlay.setAlpha(1f);
        mCard.setScaleX(1f);
        mCard.setScaleY(1f);
    }

    private void startServerAndBind() {
        stopServer();
        String url;
        try {
            mServer = UploadServer.startNew(mActivity, new WallpaperRepo(mActivity),
                    new UploadServer.UploadListener() {
                        @Override
                        public void onUploaded(List<String> savedPaths) {
                            if(mActivity.isFinishing() || mActivity.isDestroyed()) return;
                            if(savedPaths == null || savedPaths.isEmpty()) return;
                            Toast.makeText(mActivity,
                                    mActivity.getString(R.string.pair_uploaded_n, savedPaths.size()),
                                    Toast.LENGTH_LONG).show();
                            // The picture has landed: the QR has done its job (as in Settings).
                            close();
                            if(mListener != null) {
                                mListener.onUploaded(savedPaths.get(savedPaths.size() - 1), savedPaths.size());
                            }
                        }
                    });
            url = mServer.getUrl();
        } catch(Exception e) {
            stopServer();
            Toast.makeText(mActivity, "Server error: " + e.getMessage(), Toast.LENGTH_LONG).show();
            showNoWifi();
            return;
        }
        if(url == null) {
            // Same as Settings: no LAN address, no server left running, the same hint.
            stopServer();
            showNoWifi();
            return;
        }
        showUrl(url);
    }

    private void showUrl(String url) {
        mShownUrl = url;
        Bitmap bmp = null;
        try { bmp = QrCode.generate(url, 600); } catch(Throwable ignored) { }
        mQr.setImageBitmap(bmp);
        mQr.setVisibility(View.VISIBLE);
        mHint.setText(R.string.pair_scan_hint);
        mUrl.setText(url);
        mUrl.setVisibility(View.VISIBLE);
        mStatus.setText(R.string.pair_waiting);
        mStatus.setVisibility(View.VISIBLE);
        mRefresh.setContentDescription(mActivity.getString(R.string.qr_refresh));
    }

    private void showNoWifi() {
        mShownUrl = null;
        mQr.setImageBitmap(null);
        mQr.setVisibility(View.GONE);
        mHint.setText(R.string.pair_no_wifi);
        mUrl.setVisibility(View.GONE);
        mStatus.setVisibility(View.GONE);
        mRefresh.setContentDescription(mActivity.getString(R.string.qr_refresh_retry));
    }

    /**
     * The refresh glyph. With a running server it re-reads the address (Wi-Fi changed) exactly as
     * Settings' refresh does; with none (no Wi-Fi earlier) it is Settings' "try again".
     */
    private void refresh() {
        if(mServer == null) {
            startServerAndBind();
            return;
        }
        String fresh = mServer.getUrl();
        if(fresh == null) {
            Toast.makeText(mActivity, R.string.pair_no_wifi, Toast.LENGTH_LONG).show();
            return;
        }
        if(fresh.equals(mShownUrl)) {
            Toast.makeText(mActivity, mActivity.getString(R.string.qr_refresh_same, fresh),
                    Toast.LENGTH_LONG).show();
            return;
        }
        showUrl(fresh);
        Toast.makeText(mActivity, mActivity.getString(R.string.qr_refresh_done, fresh),
                Toast.LENGTH_LONG).show();
    }

    private void stopServer() {
        if(mServer != null) {
            try { mServer.stop(); } catch(Exception ignored) { }
            mServer = null;
        }
    }

    /** A short press-in on touch, so a tap on a car screen visibly lands. */
    @SuppressLint("ClickableViewAccessibility")
    static void pressFeedback(View v) {
        v.setOnTouchListener((view, e) -> {
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90)
                            .setInterpolator(new DecelerateInterpolator()).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140)
                            .setInterpolator(new DecelerateInterpolator()).start();
                    break;
            }
            return false;   // the click itself still happens
        });
    }
}
