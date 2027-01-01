package io.github.bownz.dk64recomp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * DK64 second screen (e.g. the AYN Thor's lower display), themed after the jungle-and-wood
 * look of Donkey Kong Country Returns 3D's touch screen:
 *
 *  - top-left: first-person view toggle (C-Up) on a barrel lid;
 *  - top: the game's own bobbing health melons, read live;
 *  - right column: one-tap Z + C moves for the current Kong, shown once they're bought;
 *  - centre: a barrel per Kong (with its face once freed) and that Kong's collectibles.
 *
 * Buttons drive the shared virtual gamepad ({@link TouchInput}); game values come from
 * {@link GameState} (read-only); icons from the player's ROM ({@link RomIcons}).
 */
public final class BottomScreenView extends View {

    private static final String[] KONG_NAMES = { "Donkey Kong", "Diddy Kong", "Lanky Kong", "Tiny Kong", "Chunky Kong", "Krusha" };
    private static final String[] KONG_SHORT = { "DK", "Diddy", "Lanky", "Tiny", "Chunky", "Krusha" };
    private static final int[] KONG_COLORS = {
        Color.rgb(242, 194, 48), Color.rgb(217, 56, 58), Color.rgb(60, 120, 216),
        Color.rgb(155, 89, 208), Color.rgb(76, 175, 80), Color.rgb(132, 146, 170),
    };

    // Jungle and wood palette.
    private static final int JUNGLE_TOP = Color.rgb(24, 70, 44);
    private static final int JUNGLE_BOTTOM = Color.rgb(10, 30, 20);
    private static final int WOOD_LIGHT = Color.rgb(150, 96, 48);
    private static final int WOOD_DARK = Color.rgb(104, 62, 28);
    private static final int WOOD_SEAM = Color.rgb(70, 40, 16);
    private static final int WOOD_EDGE = Color.rgb(52, 29, 10);
    private static final int WOOD_SHINE = Color.argb(110, 214, 160, 96);
    private static final int BANANA = Color.rgb(255, 214, 40);
    private static final int OUTLINE = Color.rgb(58, 30, 6);
    private static final int CREAM = Color.rgb(255, 244, 214);
    private static final int COMPLETE = Color.rgb(140, 230, 110);

    // Input timing. DK64 reads input once per game frame (~33 ms at 30 fps), so each step
    // lasts a few frames: hold Z, press C while Z is still held, then let go.
    private static final long Z_LEAD_MS = 100;
    private static final long C_HOLD_MS = 150;
    private static final long Z_TAIL_MS = 60;
    private static final long POLL_MS = 150;


    private static final TouchMoves.Move[] ACTIONS = { TouchMoves.Move.ORANGE, TouchMoves.Move.WEAPON, TouchMoves.Move.INSTRUMENT, TouchMoves.Move.CAMERA };

    private final Handler handler = new Handler(Looper.getMainLooper());
    // Moves (action buttons, first person, the dynamic button) are shared with the on-screen
    // controller (TouchMoves), and so is the game state they read.
    private final TouchMoves moves = TouchMoves.get();
    private final GameState state = moves.state;
    private final Runnable movesChanged = this::invalidate;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Layout, in pixels (computed in onSizeChanged).
    private final RectF[] actionRects = { new RectF(), new RectF(), new RectF(), new RectF() };
    // Bottom Screen Buttons "Appear on Z": where the action buttons sit when slid in, and how far
    // in each slot is (0 out of sight .. 1 in place). Slot 0 is the dynamic button (Cancel,
    // Orangstand, a Z + B move), slots 1-4 the action buttons. They slide in top first while Z
    // is held on the controller, and out again in the same order when it's let go.
    private final RectF[] slideHome = { new RectF(), new RectF(), new RectF(), new RectF() };
    private final float[] slideIn = new float[5];
    private float zDynX, zDynY, zDynR;   // the dynamic button's slot, slid in
    private float slideAway;
    private boolean fpShown = true;      // Bottom Screen First Person Button
    private boolean fpSetting = true;
    private static final long SLIDE_MS = 170, SLIDE_STAGGER_MS = 60;
    private int buttonsMode = GameState.BUTTONS_ON;
    private boolean zShown;
    private long zChangedAt, slideTickAt;
    /** Tabs: the five Kongs (and Krusha, with Krusha Expansion), then shared (non-Kong) collectibles. */
    private static final int SHARED_TAB = GameState.MAX_KONGS;
    private int tabCount = GameState.KONG_COUNT;   // shared items are on the pause screen
    private final RectF[] tabRects = new RectF[GameState.MAX_KONGS];
    private final RectF locationRect = new RectF();
    private final RectF carryRect = new RectF();
    private final RectF pauseHeadRect = new RectF(), pausePrevRect = new RectF(), pauseNextRect = new RectF(), pauseTableRect = new RectF();
    private int pauseLevel = -1;     // pause screen: the level shown (-1: all levels)
    private boolean wasPaused;
    private final RectF panelRect = new RectF();
    private final RectF tmp = new RectF();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap logo;
    private boolean logoTried;
    private final RectF tmp2 = new RectF();
    private final RectF boardRect = new RectF();
    private final RectF barrelRect = new RectF();
    private final Path path = new Path();
    private float fpX, fpY, fpR;
    private float osX, osY, osR;
    private float healthX, healthY, melonR;
    private float unit;
    private float rowText;

    private int selectedKong = -1;   // -1: follow the Kong being played
    private boolean buttonsShown = true;   // Bottom Screen Buttons (Input > Touch)

    /** Looking at another Kong goes back to the one being played after this long. */
    private static final long LOOK_TIMEOUT_MS = 60_000;
    private final Runnable lookTimeout = () -> {
        if (selectedKong != -1) {
            selectedKong = -1;
            invalidate();
        }
    };
    private boolean active;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            boolean changed = moves.refresh();
            if (state.paused && !wasPaused) {
                pauseLevel = state.level >= 0 ? state.level : -1;   // open on where you are
                pauseSlideFrom = NO_LEVEL;   // the table slides in from the right
                pauseSlideDir = 1;
                startAnim("pauseSlide");
            }
            wasPaused = state.paused;
            boolean cancelBefore = cancelShown;
            cancelShown = moves.showCancel();
            changed |= cancelShown != cancelBefore;
            if (changed) {
                invalidate();
            }
            RomIcons.ensureLoaded(BottomScreenView.this::postInvalidate);
            if (state.inGame()) {   // the font's metrics are the game's own data
                GameFont.ensureLoaded(BottomScreenView.this::postInvalidate);
            }
            if (active) {
                handler.postDelayed(this, POLL_MS);
            }
        }
    };

    public BottomScreenView(Context context) {
        super(context);
        for (int i = 0; i < tabRects.length; i++) {
            tabRects[i] = new RectF();
        }
        // A chunky cartoon face close to the game's pause-screen lettering (Luckiest Guy,
        // Apache 2.0, assets/fonts). Falls back to bold sans if it can't be loaded.
        try {
            text.setTypeface(android.graphics.Typeface.createFromAsset(context.getAssets(), "fonts/LuckiestGuy-Regular.ttf"));
        } catch (RuntimeException e) {
            text.setFakeBoldText(true);
        }
        setHapticFeedbackEnabled(true);
        setContentDescription("DK64 bottom screen: health, collectibles and action buttons");
    }

    // ------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------

    /** Takes or gives up the shared virtual gamepad, and starts or stops reading the game. */
    public void setActive(boolean active) {
        if (this.active == active) {
            return;
        }
        this.active = active;
        if (active) {
            moves.addListener(movesChanged);
            moves.acquire();
            handler.post(poll);
        } else {
            cancel();
            handler.removeCallbacksAndMessages(null);
            moves.release();
            moves.removeListener(movesChanged);
        }
    }

    /** Stops any move in progress and lets go of every input (e.g. when the app pauses). */
    public void cancel() {
        handler.removeCallbacksAndMessages(null);
        moves.cancel();
        if (swapTarget >= 0) {
            swapEnd();
        }
        if (active) {
            handler.post(poll);
        }
    }

    // ------------------------------------------------------------------------------
    // Touch Kong Swap (with the Tag Anywhere mod)
    // ------------------------------------------------------------------------------
    //
    // Tag Anywhere swaps to the next / previous freed Kong on D-pad Right / Left. To reach the
    // tapped Kong, the D-pad is pressed (directly, like the action buttons) in the shorter
    // direction and held until the Kong changes, released, and repeated until it's the
    // tapped one. The mod ignores the D-pad while tagging isn't allowed (in the air, holding
    // something, ...); if the Kong doesn't change in time the swap gives up.
    //
    // With Krusha Expansion, only its own Tag Anywhere setting can tag Krusha (the Tag
    // Anywhere mod knows just the five Kongs, and takes the D-pad over when both are on).

    private static final long SWAP_TICK_MS = 20;
    private static final long SWAP_STEP_TIMEOUT_MS = 700;
    private static final long SWAP_RELEASE_MS = 90;

    private int swapTarget = -1;
    private int swapButton;
    private int swapFrom;
    private long swapStepStart;
    private long swapReleasedAt;
    private boolean swapPressed;
    private boolean swapHintShown;
    private int swapSteps;

    /**
     * Swaps to Kong {@code k} if Touch Kong Swap is on. Returns false to fall back to just
     * showing that Kong's tab.
     */
    private boolean trySwap(int k, boolean current) {
        int bits = GameState.kongSwap();
        if ((bits & GameState.SWAP_SETTING) == 0) {
            return false;
        }
        boolean standalone = (bits & GameState.SWAP_MOD) != 0;
        if (!standalone && (bits & GameState.SWAP_KRUSHA_TAG) == 0) {
            swapHint(state.krusha
                ? "Touch Kong Swap needs Tag Anywhere: turn it on in the Krusha Expansion mod's settings, then restart the game."
                : "Touch Kong Swap needs the Tag Anywhere mod: enable it in Mods, then restart the game.");
            return false;
        }
        if (standalone && state.krusha && (k == GameState.KRUSHA || state.currentKong == GameState.KRUSHA)) {
            swapHint("The Tag Anywhere mod can't tag Krusha: disable it, and turn on Tag Anywhere in the Krusha Expansion mod's settings.");
            return false;
        }
        selectedKong = -1;   // follow the Kong being played
        if (current || swapTarget >= 0 || moves.running != null) {
            invalidate();
            return true;
        }
        if ((bits & GameState.SWAP_PLAYING) == 0) {
            return true;     // paused or in a cutscene: the D-pad would go to a menu
        }
        // Count steps each way through the freed Kongs (the mod skips locked ones). Krusha's
        // own Tag Anywhere never skips him, so don't go the way that passes him.
        int ring = standalone ? GameState.KONG_COUNT : state.kongCount();
        int right = 0, left = 0;
        for (int i = 1, kong = state.currentKong; i <= ring; i++) {
            kong = (kong + 1) % ring;
            if (!isLocked(kong)) {
                right += kong == GameState.KRUSHA && k != kong ? ring : 1;
            }
            if (kong == k) {
                break;
            }
        }
        for (int i = 1, kong = state.currentKong; i <= ring; i++) {
            kong = (kong + ring - 1) % ring;
            if (!isLocked(kong)) {
                left += kong == GameState.KRUSHA && k != kong ? ring : 1;
            }
            if (kong == k) {
                break;
            }
        }
        swapButton = right <= left ? TouchInput.N64_DPAD_RIGHT : TouchInput.N64_DPAD_LEFT;
        swapTarget = k;
        swapSteps = 0;
        // The game counts only the chosen Kong as freed while this runs, so one step of
        // Tag Anywhere lands straight on them.
        GameState.setTagTarget(k);
        Haptics.tap(this);
        swapPress();
        handler.postDelayed(swapTick, SWAP_TICK_MS);
        invalidate();
        return true;
    }

    private void swapHint(String hint) {
        if (!swapHintShown) {
            swapHintShown = true;
            android.widget.Toast.makeText(getContext(), hint, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void swapPress() {
        if (++swapSteps > state.kongCount()) {
            swapEnd();   // went all the way round without reaching it
            return;
        }
        swapFrom = state.currentKong;
        swapStepStart = android.os.SystemClock.uptimeMillis();
        swapPressed = true;
        TouchInput.setN64Buttons(swapButton);
    }

    private void swapEnd() {
        GameState.setTagTarget(-1);
        TouchInput.setN64Buttons(0);
        swapPressed = false;
        swapTarget = -1;
        invalidate();
    }

    private final Runnable swapTick = new Runnable() {
        @Override
        public void run() {
            if (swapTarget < 0) {
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (state.refresh()) {
                invalidate();
            }
            if (!state.inGame() || (GameState.kongSwap() & GameState.SWAP_PLAYING) == 0 && !swapPressed) {
                swapEnd();
                return;
            }
            if (swapPressed) {
                if (state.currentKong != swapFrom) {
                    // This step worked; let go so the mod sees the next press.
                    TouchInput.setN64Buttons(0);
                    swapPressed = false;
                    swapReleasedAt = now;
                    if (state.currentKong == swapTarget) {
                        swapEnd();
                        return;
                    }
                } else if (now - swapStepStart > SWAP_STEP_TIMEOUT_MS) {
                    swapEnd();   // can't tag here right now
                    return;
                }
            } else if (now - swapReleasedAt >= SWAP_RELEASE_MS) {
                swapPress();
            }
            handler.postDelayed(this, SWAP_TICK_MS);
        }
    };

    // ------------------------------------------------------------------------------
    // The dynamic button (Orangstand, Z + B moves, Cancel): the moves are in TouchMoves
    // ------------------------------------------------------------------------------

    /** A round orange badge with the Kong's face, named after the move. */
    private void drawZbMoveButton(Canvas c) {
        String name = moves.zbMoveName();
        boolean enabled = moves.zbMoveUsable();
        float r = osR * 0.92f;
        float cy = osY - osR * 0.08f;
        int saved = c.saveLayerAlpha(osX - osR * 1.1f, osY - osR * 1.1f, osX + osR * 1.1f, osY + osR * 1.1f, enabled ? 255 : 90);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(OUTLINE);
        c.drawCircle(osX, cy, r, paint);
        int top = moves.zbBusy ? Color.rgb(250, 200, 90) : Color.rgb(200, 130, 50);
        int bottom = moves.zbBusy ? Color.rgb(200, 120, 30) : Color.rgb(120, 70, 20);
        paint.setAlpha(255);
        paint.setShader(lg(0, cy - r, 0, cy + r, top, bottom));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.006f);
        paint.setColor(moves.zbBusy ? BANANA : Color.argb(140, 255, 255, 255));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setStyle(Paint.Style.FILL);
        if (!RomIcons.draw(c, RomIcons.face[state.currentKong], osX, cy, r * 0.62f)) {
            DkIcons.eye(c, osX, cy, r * 0.5f);
        }
        tmp.set(osX - osR * 0.95f, osY + osR * 0.58f, osX + osR * 0.95f, osY + osR * 0.98f);
        tagPlate(c, tmp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText(name, tmp.width() * 0.8f, tmp.height() * 0.66f));
        outlined(c, name, tmp.centerX(), tmp.centerY() + text.getTextSize() * 0.36f, CREAM);
        c.restoreToCount(saved);
    }

    // ------------------------------------------------------------------------------
    // Ending a Kong barrel ability (same place as the Orangstand button)
    // ------------------------------------------------------------------------------
    //
    // Mini Monkey, Hunky Chunky, Strong Kong, Rocketbarrel, Baboon Balloon and the like use
    // up crystal coconuts while they last, and Z + C-Left ends them (code_CEAE0.c). The
    // button shows while the game reports one, or while crystals are running down.

    private boolean cancelShown;

    // ---- Cutscene skip -----------------------------------------------------------------

    private final RectF skipRect = new RectF();
    private boolean skipBusy;

    private void drawSkipButton(Canvas c) {
        float w = getWidth(), h = getHeight();
        float bw = Math.min(w * 0.42f, unit * 0.36f), bh = Math.min(h * 0.14f, unit * 0.115f);
        float margin = unit * 0.04f;   // bottom-right corner
        skipRect.set(w - margin - bw, h - margin - bh, w - margin, h - margin);
        float squash = animProgress("squashskip", SQUASH_MS);
        int saved = c.save();
        if (squash >= 0) {
            float k = 1f - 0.08f * (float) Math.sin(Math.PI * squash);
            c.scale(k, k, skipRect.centerX(), skipRect.centerY());
        }
        float r = bh / 2;
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(null);
        paint.setColor(Color.argb(140, 0, 0, 0));
        tmp.set(skipRect.left, skipRect.top + bh * 0.08f, skipRect.right, skipRect.bottom + bh * 0.08f);
        c.drawRoundRect(tmp, r, r, paint);
        paint.setShader(new android.graphics.LinearGradient(0, skipRect.top, 0, skipRect.bottom,
            Color.rgb(255, 214, 90), Color.rgb(214, 132, 24), android.graphics.Shader.TileMode.CLAMP));
        paint.setAlpha(skipBusy ? 150 : 255);
        c.drawRoundRect(skipRect, r, r, paint);
        paint.setShader(null);
        paint.setAlpha(255);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(2f, bh * 0.06f));
        paint.setColor(OUTLINE);
        c.drawRoundRect(skipRect, r, r, paint);
        paint.setStyle(Paint.Style.FILL);
        // Label, then a "skip" arrow pair to its right.
        String label = "Skip";
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText(label, bw * 0.5f, bh * 0.5f));
        float labelX = skipRect.centerX() - bh * 0.32f;
        outlined(c, label, labelX, skipRect.centerY() + text.getTextSize() * 0.36f, CREAM);
        float ax = labelX + textWidth(label) / 2 + bh * 0.22f, ay = skipRect.centerY(), as = bh * 0.2f;
        android.graphics.Path arrows = new android.graphics.Path();
        for (int i = 0; i < 2; i++) {
            float x0 = ax + i * as * 0.95f;
            arrows.moveTo(x0, ay - as);
            arrows.lineTo(x0 + as, ay);
            arrows.lineTo(x0, ay + as);
            arrows.close();
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(Math.max(2f, bh * 0.08f));
        paint.setColor(OUTLINE);
        c.drawPath(arrows, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(CREAM);
        c.drawPath(arrows, paint);
        c.restoreToCount(saved);
    }

    /** Presses Start for a moment, the game's own cutscene skip. */
    private void skipCutscene() {
        if (skipBusy) {
            return;
        }
        Haptics.tap(this);
        startAnim("squashskip");
        skipBusy = true;
        TouchInput.setN64Buttons(TouchInput.N64_START);
        handler.postDelayed(() -> TouchInput.setN64Buttons(0), 120);
        handler.postDelayed(() -> {
            skipBusy = false;
            invalidate();
        }, 600);
        invalidate();
    }

    /** A round red badge with the Kong's face and a cross: ends the barrel ability. */
    private void drawCancelButton(Canvas c) {
        boolean enabled = !state.paused;
        float r = osR * 0.92f;
        float cy = osY - osR * 0.08f;
        int saved = c.saveLayerAlpha(osX - osR * 1.1f, osY - osR * 1.1f, osX + osR * 1.1f, osY + osR * 1.1f, enabled ? 255 : 90);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(OUTLINE);
        c.drawCircle(osX, cy, r, paint);
        int top = moves.cancelBusy ? Color.rgb(255, 140, 120) : Color.rgb(220, 70, 50);
        int bottom = moves.cancelBusy ? Color.rgb(200, 60, 40) : Color.rgb(120, 20, 15);
        paint.setAlpha(255);
        paint.setShader(lg(0, cy - r, 0, cy + r, top, bottom));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.006f);
        paint.setColor(moves.cancelBusy ? BANANA : Color.argb(140, 255, 255, 255));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setStyle(Paint.Style.FILL);
        int kong = state.currentKong;
        if (kong < 0 || kong >= state.kongCount() || !RomIcons.draw(c, RomIcons.face[kong], osX, cy, r * 0.55f)) {
            DkIcons.eye(c, osX, cy, r * 0.45f);
        }
        // Cross over the face.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        float k = r * 0.42f;
        paint.setStrokeWidth(r * 0.2f);
        paint.setColor(OUTLINE);
        c.drawLine(osX - k, cy - k, osX + k, cy + k, paint);
        c.drawLine(osX - k, cy + k, osX + k, cy - k, paint);
        paint.setStrokeWidth(r * 0.12f);
        paint.setColor(CREAM);
        c.drawLine(osX - k, cy - k, osX + k, cy + k, paint);
        c.drawLine(osX - k, cy + k, osX + k, cy - k, paint);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStyle(Paint.Style.FILL);
        tmp.set(osX - osR * 0.95f, osY + osR * 0.58f, osX + osR * 0.95f, osY + osR * 0.98f);
        tagPlate(c, tmp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText("Cancel", tmp.width() * 0.8f, tmp.height() * 0.66f));
        outlined(c, "Cancel", tmp.centerX(), tmp.centerY() + text.getTextSize() * 0.36f, CREAM);
        c.restoreToCount(saved);
    }

    /** A round badge like the first-person one: Lanky's face, upside down. */
    private void drawOrangstandButton(Canvas c) {
        boolean pressed = moves.orangstand || moves.orangstandBusy;
        boolean enabled = !state.paused && (moves.orangstand || (!state.swimming && !state.climbing && !state.gunOut));
        float r = osR * 0.92f;
        float cy = osY - osR * 0.08f;
        int saved = c.saveLayerAlpha(osX - osR * 1.1f, osY - osR * 1.1f, osX + osR * 1.1f, osY + osR * 1.1f, enabled ? 255 : 90);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(OUTLINE);
        c.drawCircle(osX, cy, r, paint);
        int top = pressed ? Color.rgb(250, 200, 90) : Color.rgb(200, 130, 50);
        int bottom = pressed ? Color.rgb(200, 120, 30) : Color.rgb(120, 70, 20);
        paint.setAlpha(255);
        paint.setShader(lg(0, cy - r, 0, cy + r, top, bottom));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.006f);
        paint.setColor(pressed ? BANANA : Color.argb(140, 255, 255, 255));
        c.drawCircle(osX, cy, r * 0.87f, paint);
        paint.setStyle(Paint.Style.FILL);
        c.save();
        c.rotate(180f, osX, cy);
        if (!RomIcons.draw(c, RomIcons.face[GameState.LANKY], osX, cy, r * 0.62f)) {
            DkIcons.eye(c, osX, cy, r * 0.5f);
        }
        c.restore();
        tmp.set(osX - osR * 0.95f, osY + osR * 0.58f, osX + osR * 0.95f, osY + osR * 0.98f);
        tagPlate(c, tmp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText("Orangstand", tmp.width() * 0.86f, tmp.height() * 0.66f));
        outlined(c, "Orangstand", tmp.centerX(), tmp.centerY() + text.getTextSize() * 0.36f, CREAM);
        c.restoreToCount(saved);
    }

    /** The tab being shown: a Kong (0-4, 5: Krusha) or SHARED_TAB. */
    private int displayedKong() {
        // In a Tag Barrel: whoever you're looking at.
        int tag = state.inGame() ? GameState.tagBarrelKong() : -1;
        if (tag >= 0 && !isLocked(tag)) {
            return tag;
        }
        if (selectedKong == SHARED_TAB || (selectedKong >= 0 && !isLocked(selectedKong))) {
            return selectedKong;
        }
        return state.inGame() ? state.currentKong : GameState.DK;
    }

    /** The Kong you play as; in a Tag Barrel, the one you're looking at. */
    private int playingKong() {
        if (!state.inGame()) {
            return GameState.DK;
        }
        int tag = GameState.tagBarrelKong();
        return tag >= 0 && !isLocked(tag) ? tag : state.currentKong;
    }

    /** Kongs not freed yet in the running game (unknown before a game starts: all shown). */
    private boolean isLocked(int k) {
        return k < state.kongCount() && state.inGame() && !state.isFreed(k);
    }

    // Movement Polish: an action button pressed while another move is running (or the Kong is
    // busy, e.g. mid-roll) is kept for half a second and done as soon as it can be.
    private TouchMoves.Move bufferedMove;
    private long bufferedUntil;
    private final Runnable bufferTick = new Runnable() {
        @Override
        public void run() {
            if (bufferedMove == null) {
                return;
            }
            if (android.os.SystemClock.uptimeMillis() > bufferedUntil || !state.inGame() || state.paused) {
                bufferedMove = null;
                return;
            }
            if (moves.running == null && moves.available(bufferedMove)) {
                TouchMoves.Move m = bufferedMove;
                bufferedMove = null;
                doMove(m);
                return;
            }
            handler.postDelayed(this, 30);
        }
    };

    private void bufferMove(TouchMoves.Move move) {
        bufferedMove = move;
        bufferedUntil = android.os.SystemClock.uptimeMillis() + 500;
        handler.removeCallbacks(bufferTick);
        handler.postDelayed(bufferTick, 30);
    }

    /** Performs a move from one of this screen's buttons, with its squash. */
    private void doMove(TouchMoves.Move move) {
        if (moves.running == null) {
            startAnim("squash" + move);
        }
        moves.perform(move, this);
        invalidate();
    }

    /** Whether the Kong shown (the one played, or looked at in a Tag Barrel) has this move. */
    private boolean owned(TouchMoves.Move move) {
        return moves.owned(move, playingKong());
    }

    // ------------------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutFor(w, h);
    }

    void layoutFor(int w, int h) {
        unit = Math.min(w, h);
        float m = unit * 0.03f;

        buttonsMode = GameState.bottomButtonsMode();
        buttonsShown = buttonsMode == GameState.BUTTONS_ON;
        fpSetting = GameState.bottomFirstPerson();
        fpShown = buttonsMode != GameState.BUTTONS_OFF && fpSetting;
        float left = m, right;
        // Right column: four action buttons. With Appear on Z it's five slots: the dynamic
        // button on top, then the four action buttons.
        float colW = Math.min(w * 0.27f, h * 0.27f);
        float colLeft = w - m - colW;
        float colGap = m * 0.7f;
        int slots = buttonsMode == GameState.BUTTONS_ON_Z ? 5 : 4;
        float cellH = (h - 2 * m - (slots - 1) * colGap) / slots;
        for (int i = 0; i < 4; i++) {
            float top = m + (i + slots - 4) * (cellH + colGap);
            slideHome[i].set(colLeft, top, w - m, top + cellH);
        }
        zDynR = Math.min(cellH, colW) * 0.48f;
        zDynX = colLeft + colW / 2f;
        zDynY = m + cellH / 2f;
        slideAway = w - colLeft + m;
        if (buttonsShown) {
            for (int i = 0; i < 4; i++) {
                actionRects[i].set(slideHome[i]);
            }
            right = colLeft - m;
        } else {
            // Bottom Screen Buttons off (or appearing on Z): no button column; everything else
            // spreads across.
            for (RectF r : actionRects) {
                r.setEmpty();
            }
            right = w - m;
        }

        // Left area (the whole width without the buttons).
        fpR = Math.min(unit * 0.085f, (right - left) * 0.12f);
        fpX = left + fpR;
        fpY = m + fpR;

        melonR = fpR * 0.75f;
        // Without the first-person button the melons start at the left edge.
        healthX = fpShown ? fpX + fpR + m * 1.8f + melonR : left + melonR;
        healthY = fpY;

        // Lanky's Orangstand toggle, at the right end of the top row, after up to 3 melons.
        float healthRight = healthX + 2 * melonR * 2.4f + melonR * 1.1f;
        osR = Math.max(fpR * 0.5f, Math.min(fpR * 0.8f, (right - healthRight - m * 0.4f) / 2f));
        osX = right - osR;
        osY = fpY;

        // Under the top row: what the Kong is carrying; then the panel; Kong tabs at the bottom.
        float carryTop = m + 2 * fpR + m;
        float carryH = unit * 0.1f;
        carryRect.set(left, carryTop, right, carryTop + carryH);
        // Bigger barrels when they have the whole width.
        float tabH = unit * (buttonsShown ? 0.13f : 0.17f);
        float tabsTop = h - m - tabH;
        tabCount = state.kongCount();
        float tabGap = m * 0.5f;
        float tabW = (right - left - tabGap * (tabCount - 1)) / tabCount;
        for (int i = 0; i < tabRects.length; i++) {
            float l = left + i * (tabW + tabGap);
            if (i < tabCount) {
                tabRects[i].set(l, tabsTop, l + tabW, tabsTop + tabH);
            } else {
                tabRects[i].setEmpty();
            }
        }
        locationRect.setEmpty();
        panelRect.set(left, carryRect.bottom + m * 0.6f, right, tabsTop - m * 0.6f);

        // Pause screen: header (arrows + level name) and the table under it.
        float headH = unit * 0.13f;
        pauseHeadRect.set(m, m, w - m, m + headH);
        pausePrevRect.set(m, m, m + headH, m + headH);
        pauseNextRect.set(w - m - headH, m, w - m, m + headH);
        pauseTableRect.set(m, m + headH + m * 0.6f, w - m, h - m);
    }

    // ------------------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------------------

    // Cutscenes: the bottom screen dims down (and back up afterwards) so it doesn't draw the
    // eye while there's nothing on it.
    private static final float CUTSCENE_DIM = 0.72f;     // how dark, 0-1
    private static final float DIM_FADE_MS = 700f;
    private float dim = 0f;
    private long dimTime = 0;

    private void drawDim(Canvas canvas) {
        long now = android.os.SystemClock.uptimeMillis();
        float dt = dimTime == 0 ? 0f : Math.min(100f, now - dimTime);
        dimTime = now;
        // Also the menus once the logo has gone (title screen, file select...), until a game starts.
        boolean menus = !state.inGame() && titleGone;
        float target = menus || (state.inGame() && state.cutscene && !state.paused) ? 1f : 0f;
        if (dim != target) {
            float step = dt / DIM_FADE_MS;
            dim = target > dim ? Math.min(target, dim + step) : Math.max(target, dim - step);
            animating = true;
        }
        if (dim > 0f) {
            // Ease in and out.
            float e = dim * dim * (3f - 2f * dim);
            canvas.drawColor(Color.argb(Math.round(255 * CUTSCENE_DIM * e), 0, 0, 0));
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        animating = false;
        drawContent(canvas);
        drawDim(canvas);
        if (animating) {
            postInvalidateOnAnimation();
        } else if (titleIdle || (state.inGame() && !state.paused && !state.cutscene)) {
            // The health melons' gentle idle bob: a light 20 FPS redraw, not every display frame.
            postInvalidateDelayed(IDLE_FRAME_MS);
        } else {
            postInvalidateDelayed(2000);   // the backdrop's slow drift (a pixel at a time)
        }
    }

    private void drawContent(Canvas canvas) {
        titleIdle = false;
        drawJungle(canvas, getWidth(), getHeight());
        if (!state.inGame()) {
            drawTitle(canvas, getWidth(), getHeight());
            return;
        }
        if (state.paused) {
            drawPauseProgress(canvas);
            return;
        }
        if (state.cutscene) {
            // Cutscenes: just the jungle. (DK64 doesn't let Start skip its in-game cutscenes,
            // so there's no Skip button; drawSkipButton is kept for a real skip later.)
            return;
        }
        watch("kong", state.currentKong, "tab" + state.currentKong);
        if (GameState.bottomButtonsMode() != buttonsMode || GameState.bottomFirstPerson() != fpSetting
                || state.kongCount() != tabCount) {
            layoutFor(getWidth(), getHeight());   // a setting changed, or Krusha is (or isn't) in
        }
        if (fpShown) {
            drawFirstPersonButton(canvas);
        }
        drawHealth(canvas);
        if (buttonsShown) {
            drawDynamic(canvas);
        }
        drawTabs(canvas);
        drawKongPanel(canvas);
        drawCarrying(canvas);   // after the panel, so its icons can poke out over it
        if (buttonsShown) {
            drawActions(canvas);
        } else if (buttonsMode == GameState.BUTTONS_ON_Z) {
            drawSlidingActions(canvas);
        }
    }

    /**
     * Appear on Z: while Z is held on the controller, the action buttons slide in over the right
     * side, the top one first and the others just after; when it's let go they slide back out
     * in the same order.
     */
    /** The dynamic button (Cancel, Orangstand or a Z + B move), if there's one right now. */
    private boolean hasDynamic() {
        return moves.showCancel() || moves.showOrangstand() || moves.zbMoveName() != null;
    }

    private void drawDynamic(Canvas canvas) {
        if (moves.showCancel()) {
            drawCancelButton(canvas);
        } else if (moves.showOrangstand()) {
            drawOrangstandButton(canvas);
        } else if (moves.zbMoveName() != null) {
            drawZbMoveButton(canvas);
        }
    }

    private static float slideEase(float in) {
        float t = 1f - in;
        return 1f - t * t * t;   // quick, then settling into place
    }

    private void drawSlidingActions(Canvas canvas) {
        long now = android.os.SystemClock.uptimeMillis();
        float dt = slideTickAt == 0 ? 0f : Math.min(100f, now - slideTickAt);
        slideTickAt = now;
        boolean z = TouchInput.physicalZHeld();
        if (z != zShown) {
            zShown = z;
            zChangedAt = now;
        }
        float target = zShown ? 1f : 0f;
        boolean any = false;
        for (int i = 0; i < slideIn.length; i++) {
            if (slideIn[i] != target && now - zChangedAt >= i * SLIDE_STAGGER_MS) {
                float step = dt / SLIDE_MS;
                slideIn[i] = target > slideIn[i] ? Math.min(target, slideIn[i] + step) : Math.max(target, slideIn[i] - step);
            }
            if (slideIn[i] != target) {
                animating = true;
            }
            if (i == 0) {
                continue;
            }
            RectF r = actionRects[i - 1];
            if (slideIn[i] > 0f) {
                any = true;
                r.set(slideHome[i - 1]);
                r.offset((1f - slideEase(slideIn[i])) * slideAway, 0f);
            } else {
                r.setEmpty();
            }
        }
        if (slideIn[0] > 0f && hasDynamic()) {
            // Drawn in its slot at the top of the column, by moving the button there for now.
            float sx = osX, sy = osY, sr = osR;
            osX = zDynX + (1f - slideEase(slideIn[0])) * slideAway;
            osY = zDynY;
            osR = zDynR;
            drawDynamic(canvas);
            osX = sx; osY = sy; osR = sr;
        }
        if (any) {
            drawActions(canvas);
        }
    }

    /**
     * What the Kong is carrying right now: bananas held in this level (what Troff 'n' Scoff
     * takes), coins and crystal coconuts. The panel below is progress (collected of total).
     */
    private void drawCarrying(Canvas c) {
        RectF r = carryRect;
        woodPanel(c, r, r.height() * 0.3f, false);
        int k = playingKong();
        int crystals = (state.crystals + 149) / 150;   // stored in 150ths (hud.c)
        Row[] items = {
            colored(new Row("Bananas", RomIcons.of(RomIcons.banana, k), 0,
                state.level < 0 ? 0 : k == state.currentKong ? state.heldBananas : GameState.heldBananas(k, state.level), -1), KONG_COLORS[k]),
            colored(new Row("Coins", RomIcons.of(RomIcons.coin, k), 1, state.kongs[k].coins, -1), darker(KONG_COLORS[k])),
            colored(new Row("Crystal Coconuts", RomIcons.crystal, 3, crystals, -1), Color.rgb(200, 80, 160)),
        };
        float labelW = r.width() * 0.2f;
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText("Carrying", labelW * 0.85f, r.height() * 0.3f));
        outlined(c, "Carrying", r.left + labelW / 2f + r.height() * 0.15f, r.centerY() + text.getTextSize() * 0.36f, CREAM);
        float slot = (r.width() - labelW) / items.length;
        // Just the item, no badge, a little bigger than the bar is tall (it may poke out).
        float badgeR = r.height() * 0.58f;
        for (int i = 0; i < items.length; i++) {
            Row item = items[i];
            float sx = r.left + labelW + slot * i;
            float bx = sx + slot * 0.12f + badgeR, cy = r.centerY();
            String spinKey = "carry" + item.label;
            watchUp("carryv" + item.label, item.have, spinKey);
            float spin = animProgress(spinKey, SPIN_MS);
            int saved = c.save();
            iconSpin = spin;
            if (spin >= 0) {
                float pop = 1f + 0.18f * (float) Math.sin(Math.PI * spin);
                if (RomIcons.hasAnimation(item.icon)) {
                    c.scale(pop, pop, bx, cy);   // the game's own spin frames (iconFrame)
                } else {
                    float sxk = (float) Math.cos(2 * Math.PI * spin);
                    c.scale(Math.abs(sxk) < 0.08f ? 0.08f : sxk * pop, pop, bx, cy);
                }
            }
            itemIcon(c, bx, cy, badgeR, item);
            iconSpin = -1f;
            c.restoreToCount(saved);
            String value = String.valueOf(item.have);
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(fitText(value, slot - (bx - sx) - badgeR * 1.15f, r.height() * 0.46f));
            dkNumber(c, value, bx + badgeR * 1.05f, cy + text.getTextSize() * 0.36f, false);
        }
    }

    /** Krusha's five coloured keys, centred: those found, and shadows of the others. */
    private void drawKrushaKeys(Canvas c, float left, float right, float cy, float rowH) {
        int found = state.krushaKeys();
        int n = RomIcons.krushaKey.length;
        float r = rowH * 0.42f;
        float step = Math.min((right - left) / n, r * 3f);
        float x = (left + right - step * (n - 1)) / 2f;
        RomIcons.ensureAnimations();
        for (int i = 0; i < n; i++, x += step) {
            Bitmap key = RomIcons.krushaKey[i];
            if ((found & (1 << i)) == 0) {
                if (!RomIcons.drawShadow(c, key, x, cy, r)) {
                    DkIcons.key(c, x, cy, r, Color.argb(64, 255, 255, 255));
                }
                continue;
            }
            // Turning, like the Boss Keys under the table.
            if (RomIcons.hasAnimation(key)) {
                animating = true;
            }
            if (!RomIcons.draw(c, RomIcons.frame(key, android.os.SystemClock.uptimeMillis(), 12), x, cy, r)) {
                DkIcons.key(c, x, cy, r, KONG_COLORS[i]);
            }
        }
    }

    // ------------------------------------------------------------------------------
    // Pause screen: everyone's progress for a level
    // ------------------------------------------------------------------------------

    private static final String[] PAUSE_COLUMNS = { "Golden Bananas", "Bananas", "Blueprints", "Banana Medals", "Coins" };

    private static final int NO_LEVEL = Integer.MIN_VALUE;
    private static final long PAUSE_SLIDE_MS = 320;
    private int pauseSlideFrom = NO_LEVEL;   // the table sliding out (NO_LEVEL: none)
    private int pauseSlideDir = 1;           // +1: the new one comes in from the right

    private void stepPauseLevel(int dir) {
        pauseSlideFrom = pauseLevel;
        pauseSlideDir = dir;
        startAnim("pauseSlide");
        // -1 (all levels), then 0..LEVELS-1, wrapping round; levels not reached yet are skipped.
        int n = GameState.LEVELS + 1;
        for (int i = 0; i < n; i++) {
            pauseLevel = ((pauseLevel + 1 + dir) % n + n) % n - 1;
            if (state.levelReached(pauseLevel)) {
                break;
            }
        }
        Haptics.tap(this);
        invalidate();
    }

    private Row findRow(java.util.List<Row> rows, String label) {
        for (Row r : rows) {
            if (r.label.equals(label)) {
                return r;
            }
        }
        return null;
    }

    private void drawPauseProgress(Canvas c) {
        // Header: arrows either side of the level's name.
        RectF h = pauseHeadRect;
        tmp.set(pausePrevRect.right + unit * 0.02f, h.top, pauseNextRect.left - unit * 0.02f, h.bottom);
        woodPanel(c, tmp, tmp.height() * 0.3f, false);
        String title = pauseLevel < 0 ? "All Levels" : GameState.LEVEL_NAMES[pauseLevel];
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText(title, tmp.width() * 0.86f, tmp.height() * 0.5f));
        outlined(c, title, tmp.centerX(), tmp.centerY() + text.getTextSize() * 0.36f, BANANA);
        for (int i = 0; i < 2; i++) {
            RectF a = i == 0 ? pausePrevRect : pauseNextRect;
            float r = a.height() / 2f;
            woodPanel(c, a, r, false);
            arrow(c, a.centerX(), a.centerY(), r * 0.42f, i == 0 ? -1 : 1);
        }

        // Table on a wooden board.
        RectF p = pauseTableRect;
        woodPanel(c, p, unit * 0.03f, false);
        float frame = unit * 0.03f;
        RectF board = boardRect;
        board.set(p.left + frame, p.top + frame, p.right - frame, p.bottom - frame);
        float br = unit * 0.02f;
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(lg(0, board.top, 0, board.bottom, Color.rgb(46, 26, 12), Color.rgb(70, 40, 18)));
        c.drawRoundRect(board, br, br, paint);
        paint.setShader(null);

        // The table: slides out / in sideways when the level changes (and in when the pause
        // screen opens).
        float slide = animProgress("pauseSlide", PAUSE_SLIDE_MS);
        if (slide < 0f) {
            drawPauseTable(c, board, pauseLevel);
        } else {
            float e = 1f - (1f - slide) * (1f - slide) * (1f - slide);   // ease out
            float w = board.width();
            int saved = c.save();
            c.clipRect(board);
            if (pauseSlideFrom != NO_LEVEL) {
                c.translate(-pauseSlideDir * e * w, 0);
                drawPauseTable(c, board, pauseSlideFrom);
                c.translate(pauseSlideDir * w, 0);
            } else {
                c.translate(pauseSlideDir * (1f - e) * w, 0);
            }
            drawPauseTable(c, board, pauseLevel);
            c.restoreToCount(saved);
        }
    }

    /** An item's sprite on its own (no badge), animated like in the game when it can be. */
    private void sprite(Canvas c, float x, float y, float r, Row row) {
        RomIcons.ensureAnimations();
        Bitmap b = RomIcons.frame(row.icon, android.os.SystemClock.uptimeMillis(), 12);
        if (RomIcons.hasAnimation(row.icon)) {
            animating = true;
        }
        if (!RomIcons.draw(c, b, x, y, r)) {
            badge(c, x, y, r * 0.9f, row);
        }
    }

    /** The pause screen's table (one level, or all of them) on its board. */
    private void drawPauseTable(Canvas c, RectF board, int level) {
        float nameW = board.width() * 0.2f;
        float colW = (board.width() - nameW) / PAUSE_COLUMNS.length;
        float headRowH = board.height() * 0.17f;
        float footH = board.height() * 0.18f;
        float rowH = (board.height() - headRowH - footH) / state.kongCount();

        // Column icons (from DK's rows, so the per-Kong icons show DK's colour).
        java.util.List<Row> dkRows = rowsFor(GameState.DK, level);
        for (int col = 0; col < PAUSE_COLUMNS.length; col++) {
            Row r = findRow(dkRows, PAUSE_COLUMNS[col]);
            if (r == null) {
                continue;
            }
            float x = board.left + nameW + colW * (col + 0.5f), y = board.top + headRowH / 2f;
            sprite(c, x, y, Math.min(headRowH * 0.5f, colW * 0.4f), r);
        }

        for (int k = 0; k < state.kongCount(); k++) {
            float top = board.top + headRowH + k * rowH;
            boolean locked = isLocked(k);
            boolean playing = k == state.currentKong;
            tmp.set(board.left + unit * 0.01f, top + rowH * 0.08f, board.right - unit * 0.01f, top + rowH * 0.92f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(locked ? Color.rgb(40, 34, 30) : Color.rgb(58, 36, 16));
            c.drawRoundRect(tmp, tmp.height() * 0.25f, tmp.height() * 0.25f, paint);
            if (playing) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(unit * 0.006f);
                paint.setColor(BANANA);
                c.drawRoundRect(tmp, tmp.height() * 0.25f, tmp.height() * 0.25f, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            // Kong: face and colour.
            float faceR = Math.min(tmp.height() * 0.4f, nameW * 0.22f);
            float fx = board.left + nameW * 0.25f, cy = tmp.centerY();
            paint.setColor(locked ? Color.rgb(70, 64, 60) : KONG_COLORS[k]);
            c.drawCircle(fx, cy, faceR * 1.1f, paint);
            if (!locked) {
                RomIcons.draw(c, RomIcons.face[k], fx, cy, faceR);
            }
            String name = GameState.KONG_NAMES[k];
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(fitText(name, nameW * 0.52f, tmp.height() * 0.42f));
            outlined(c, name, fx + faceR * 1.35f, cy + text.getTextSize() * 0.36f, locked ? Color.rgb(140, 130, 120) : CREAM);

            if (k == GameState.KRUSHA && locked && state.krushaKeys() != 0) {
                // Instead of empty counts: the keys that free him.
                drawKrushaKeys(c, board.left + nameW, tmp.right, cy, tmp.height());
                continue;
            }

            java.util.List<Row> rows = locked ? null : rowsFor(k, level);
            for (int col = 0; col < PAUSE_COLUMNS.length; col++) {
                Row r = rows == null ? null : findRow(rows, PAUSE_COLUMNS[col]);
                String value;
                boolean complete = false;
                if (r == null || r.total == 0) {
                    value = "\u2013";
                } else if (r.total < 0) {
                    value = String.valueOf(r.have);
                } else {
                    value = r.have + "/" + r.total;
                    complete = r.have >= r.total;
                }
                text.setTextAlign(Paint.Align.CENTER);
                text.setTextSize(fitText(value, colW * 0.86f, tmp.height() * 0.46f));
                if (locked || r == null || r.total == 0) {
                    outlined(c, value, board.left + nameW + colW * (col + 0.5f), cy + text.getTextSize() * 0.36f, Color.rgb(140, 130, 120));
                } else {
                    dkNumber(c, value, board.left + nameW + colW * (col + 0.5f), cy + text.getTextSize() * 0.36f, complete);
                }
            }
        }

        // Items that belong to no Kong: fairies, crowns, keys, rainbow coins.
        java.util.List<Row> shared = rowsFor(SHARED_TAB, level);
        shared.removeIf(r -> r.total == 0 || r.label.equals("Golden Bananas"));
        float fy = board.bottom - footH / 2f;
        float slot = board.width() / Math.max(1, shared.size());
        for (int i = 0; i < shared.size(); i++) {
            Row r = shared.get(i);
            float sx = board.left + slot * i;
            float bR = Math.min(footH * 0.48f, slot * 0.2f);
            float bx = sx + slot * 0.12f + bR;
            String value = r.have + "/" + r.total;
            tmp.set(bx + bR * 0.4f, fy - bR * 0.6f, sx + slot * 0.92f, fy + bR * 0.6f);
            tag(c, tmp, value, r.have >= r.total);
            sprite(c, bx, fy, bR, r);
        }
        }

    /**
     * Shown until a save is loaded: just the game's name over the jungle. (Our own lettering;
     * the official logo artwork isn't something this app ships.)
     */
    private void drawTitle(Canvas c, int w, int h) {
        // Once the game has started (Start Game), the logo shrinks away and the screen is just
        // the jungle until a save is loaded.
        final boolean started = GameState.frameCount() > 0;
        float shrink = 1f;
        float duck = 0f;   // 0..1: the Android ducking down behind the logo
        if (started) {
            if (titleGone) {
                return;
            }
            if (!titleLeaving) {
                titleLeaving = true;
                startAnim("titleOut");
            }
            float p = animProgress("titleOut", DUCK_MS + TITLE_OUT_MS);
            if (p < 0) {
                titleGone = true;
                return;
            }
            // First the Android ducks down behind the logo, then the logo shrinks away.
            final float t = p * (DUCK_MS + TITLE_OUT_MS);
            duck = Math.min(1f, t / DUCK_MS);
            final float out = Math.max(0f, (t - DUCK_MS) / TITLE_OUT_MS);
            shrink = 1f - out * out;   // ease in
        } else {
            titleGone = false;
            titleLeaving = false;
            titleIdle = true;   // the Android peeking over the logo bobs gently
        }
        final long now = android.os.SystemClock.uptimeMillis();
        if (titleShownAt == 0) {
            titleShownAt = now;
        }
        final float since = (now - titleShownAt) / 1000f;
        // Intro: the logo pops in (overshoots, settles), then the Android pops up behind it.
        // After that the logo gently breathes and sways.
        final float pop = backOut(Math.min(1f, since / 0.6f));
        final float robotPop = backOut(Math.max(0f, Math.min(1f, (since - 0.45f) / 0.45f)));
        if (since < 1.0f) {
            animating = true;   // smooth for the intro; the idle sway runs at the idle rate
        }
        final float breathe = 1f + (float) Math.sin(now / 900.0) * 0.015f;
        final float sway = (float) Math.sin(now / 1400.0) * 1.5f;

        Bitmap logo = logo();
        if (logo != null) {
            float scale = Math.min(w * 0.78f / logo.getWidth(), h * 0.62f / logo.getHeight());
            float lw = logo.getWidth() * scale, lh = logo.getHeight() * scale;
            int saved = c.save();
            c.scale(shrink * pop * breathe, shrink * pop * breathe, w / 2f, h / 2f);
            c.rotate(sway, w / 2f, h / 2f);
            int alpha = Math.round(255 * Math.min(1f, shrink * 1.4f));
            tmp.set((w - lw) / 2, (h - lh) / 2, (w + lw) / 2, (h + lh) / 2);
            // The Android robot peeks out from behind the logo's top right: drawn first, so the
            // logo covers its lower half.
            float bob = (float) Math.sin(android.os.SystemClock.uptimeMillis() / 600.0) * lh * 0.02f;
            if (robotPop > 0f && duck < 1f) {
                // Rises up from behind the logo (and ducks back down when the game starts:
                // a little hop up, then down out of sight).
                float hop = duck < 0.25f ? -(float) Math.sin(duck / 0.25f * Math.PI) * lh * 0.04f : 0f;
                float down = duck > 0.25f ? (duck - 0.25f) / 0.75f : 0f;
                float rise = (1f - robotPop) * lh * 0.3f + hop + down * down * lh * 0.45f;
                drawAndroidRobot(c, tmp.right - lw * 0.10f, tmp.top - lh * 0.06f + bob + rise, lh * 0.34f * Math.max(0.01f, robotPop), 20f, alpha);
            }
            bitmapPaint.setAlpha(alpha);
            c.drawBitmap(logo, null, tmp, bitmapPaint);
            bitmapPaint.setAlpha(255);
            c.restoreToCount(saved);
        }
        if (started) {
            return;
        }
        // Build version, small, for bug reports.
        if (version == null) {
            version = getContext() != null ? Diagnostics.version(getContext()) : "";
        }
        if (!version.isEmpty()) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(unit * 0.035f);
            outlined(c, "v" + version, w / 2f, h - unit * 0.04f, CREAM);
        }
    }

    private static final long TITLE_OUT_MS = 550, DUCK_MS = 450;
    private long titleShownAt;

    /** Ease out with a little overshoot (0..1 -> 0..1). */
    private static float backOut(float t) {
        final float k = 1.70158f;
        final float u = t - 1f;
        return 1f + u * u * ((k + 1f) * u + k);
    }
    private boolean titleIdle, titleLeaving, titleGone;
    private static final int ANDROID_GREEN = Color.rgb(61, 220, 132);

    /**
     * The Android robot (Google, CC BY 3.0 - see assets/ANDROID-ROBOT-NOTICE.txt), drawn with
     * its head centred at (cx, cy), head width s, tilted by deg, waving its near arm.
     */
    private void drawAndroidRobot(Canvas c, float cx, float cy, float s, float deg, int alpha) {
        int saved = c.save();
        c.rotate(deg, cx, cy);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(null);
        // A dark outline first (slightly bigger shapes), then the green.
        for (int pass = 0; pass < 2; pass++) {
            float o = pass == 0 ? s * 0.06f : 0f;
            paint.setColor(pass == 0 ? OUTLINE : ANDROID_GREEN);
            paint.setAlpha(alpha);
            // Head: a half disc.
            tmp2.set(cx - s / 2 - o, cy - s / 2 - o, cx + s / 2 + o, cy + s / 2 + o);
            c.drawArc(tmp2, 180, 180, true, paint);
            // Antennae.
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(s * 0.07f + o * 2);
            c.drawLine(cx - s * 0.2f, cy - s * 0.36f, cx - s * 0.32f, cy - s * 0.6f, paint);
            c.drawLine(cx + s * 0.2f, cy - s * 0.36f, cx + s * 0.32f, cy - s * 0.6f, paint);
            paint.setStyle(Paint.Style.FILL);
            // Body.
            tmp2.set(cx - s / 2 - o, cy + s * 0.06f - o, cx + s / 2 + o, cy + s * 0.9f + o);
            c.drawRoundRect(tmp2, s * 0.12f, s * 0.12f, paint);
            // Waving arm (raised, beside the head).
            float wave = (float) Math.sin(android.os.SystemClock.uptimeMillis() / 220.0) * 12f;
            int armSaved = c.save();
            c.rotate(-150 + wave, cx + s * 0.62f, cy + s * 0.14f);
            tmp2.set(cx + s * 0.52f - o, cy + s * 0.08f - o, cx + s * 0.72f + o, cy + s * 0.62f + o);
            c.drawRoundRect(tmp2, s * 0.1f, s * 0.1f, paint);
            c.restoreToCount(armSaved);
        }
        // A red tie (knot, then the blade), with a dark outline.
        for (int pass = 0; pass < 2; pass++) {
            float o = pass == 0 ? s * 0.035f : 0f;
            paint.setColor(pass == 0 ? OUTLINE : Color.rgb(214, 40, 40));
            paint.setAlpha(alpha);
            path.reset();
            path.moveTo(cx - s * 0.09f - o, cy + s * 0.06f - o);
            path.lineTo(cx + s * 0.09f + o, cy + s * 0.06f - o);
            path.lineTo(cx + s * 0.06f + o, cy + s * 0.17f + o);
            path.lineTo(cx - s * 0.06f - o, cy + s * 0.17f + o);
            path.close();
            c.drawPath(path, paint);
            path.reset();
            path.moveTo(cx - s * 0.05f - o, cy + s * 0.17f);
            path.lineTo(cx + s * 0.05f + o, cy + s * 0.17f);
            path.lineTo(cx + s * 0.11f + o, cy + s * 0.58f);
            path.lineTo(cx, cy + s * 0.7f + o);
            path.lineTo(cx - s * 0.11f - o, cy + s * 0.58f);
            path.close();
            c.drawPath(path, paint);
        }
        // Eyes.
        paint.setColor(Color.WHITE);
        paint.setAlpha(alpha);
        c.drawCircle(cx - s * 0.2f, cy - s * 0.2f, s * 0.05f, paint);
        c.drawCircle(cx + s * 0.2f, cy - s * 0.2f, s * 0.05f, paint);
        paint.setAlpha(255);
        c.restoreToCount(saved);
    }

    private String version;

    /** The app's logo, from the APK's assets (the same one the launcher shows). */
    private Bitmap logo() {
        if (logo == null && !logoTried) {
            logoTried = true;
            try (java.io.InputStream in = getContext().getAssets().open("game/assets/Logo.png")) {
                logo = android.graphics.BitmapFactory.decodeStream(in);
            } catch (Exception | LinkageError e) {
                logo = null;
            }
        }
        return logo;
    }

    /** Deep jungle backdrop with big leaves around the edges. */
    // The jungle backdrop: drawn once into a bitmap a little bigger than the screen, then shown
    // drifting very slowly by a few pixels (a slow figure-of-eight over a couple of minutes),
    // so nothing sits on the same pixels for long (no burn-in on OLED screens).
    private Bitmap jungle;
    private int jungleW, jungleH, jungleMargin;
    private static final double DRIFT_X_MS = 97_000, DRIFT_Y_MS = 151_000;

    private void drawJungle(Canvas c, int w, int h) {
        if (w <= 0 || h <= 0) {
            return;
        }
        if (jungle == null || jungleW != w || jungleH != h) {
            jungleMargin = Math.max(4, Math.round(Math.min(w, h) * 0.02f));
            jungleW = w;
            jungleH = h;
            try {
                jungle = Bitmap.createBitmap(w + 2 * jungleMargin, h + 2 * jungleMargin, Bitmap.Config.ARGB_8888);
                paintJungle(new Canvas(jungle), w + 2 * jungleMargin, h + 2 * jungleMargin);
            } catch (OutOfMemoryError e) {
                jungle = null;
            }
        }
        if (jungle == null) {
            paint.setShader(lg(0, 0, 0, h, JUNGLE_TOP, JUNGLE_BOTTOM));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        float dx = (float) Math.sin(2 * Math.PI * (now % (long) DRIFT_X_MS) / DRIFT_X_MS) * jungleMargin;
        float dy = (float) Math.sin(2 * Math.PI * (now % (long) DRIFT_Y_MS) / DRIFT_Y_MS) * jungleMargin;
        c.drawBitmap(jungle, -jungleMargin + dx, -jungleMargin + dy, null);
    }

    /**
     * A deep-jungle scene in the spirit of DK64's levels (our own drawing, no game art): light
     * falling through the canopy, distant tree trunks, hanging vines, big palm fronds, ferns along
     * the floor and a soft vignette, all kept dark so the boards on top stand out.
     */
    private void paintJungle(Canvas c, int w, int h) {
        java.util.Random rnd = new java.util.Random(64);
        float u = Math.min(w, h);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path path = new Path();

        // Sky through the canopy: deep teal above, earthy green below.
        p.setShader(new LinearGradient(0, 0, 0, h,
            new int[] { Color.rgb(28, 84, 64), Color.rgb(22, 66, 40), Color.rgb(12, 34, 20) },
            new float[] { 0f, 0.45f, 1f }, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);

        // Sunbeams slanting down from the top left.
        for (int i = 0; i < 4; i++) {
            float x0 = w * (0.08f + 0.24f * i + rnd.nextFloat() * 0.06f);
            float bw = u * (0.06f + rnd.nextFloat() * 0.07f);
            float slant = h * 0.45f;
            path.reset();
            path.moveTo(x0, 0);
            path.lineTo(x0 + bw, 0);
            path.lineTo(x0 + bw * 2.2f + slant, h);
            path.lineTo(x0 + slant, h);
            path.close();
            p.setShader(lg(0, 0, 0, h, Color.argb(34, 236, 220, 120), Color.argb(0, 236, 220, 120)));
            c.drawPath(path, p);
        }
        p.setShader(null);

        // Distant trunks, misty.
        for (int i = 0; i < 6; i++) {
            float x = w * (i + 0.2f + rnd.nextFloat() * 0.6f) / 6f;
            float tw = u * (0.035f + rnd.nextFloat() * 0.04f);
            path.reset();
            path.moveTo(x - tw * 0.4f, 0);
            path.lineTo(x + tw * 0.4f, 0);
            path.quadTo(x + tw * 0.55f, h * 0.6f, x + tw, h);
            path.lineTo(x - tw, h);
            path.quadTo(x - tw * 0.55f, h * 0.6f, x - tw * 0.4f, 0);
            path.close();
            p.setShader(lg(0, 0, 0, h, Color.argb(70, 30, 60, 40), Color.argb(150, 26, 40, 22)));
            c.drawPath(path, p);
        }
        p.setShader(null);

        // Hanging vines with little leaves.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 7; i++) {
            float x = w * (0.05f + 0.9f * rnd.nextFloat());
            float len = h * (0.18f + rnd.nextFloat() * 0.45f);
            float sway = u * (0.03f + rnd.nextFloat() * 0.05f) * (rnd.nextBoolean() ? 1 : -1);
            path.reset();
            path.moveTo(x, -2);
            path.cubicTo(x + sway, len * 0.35f, x - sway, len * 0.7f, x + sway * 0.4f, len);
            p.setStrokeWidth(u * 0.008f);
            p.setColor(Color.argb(170, 18, 52, 26));
            c.drawPath(path, p);
            android.graphics.PathMeasure pm = new android.graphics.PathMeasure(path, false);
            float[] pos = new float[2], tan = new float[2];
            p.setStyle(Paint.Style.FILL);
            for (float d = pm.getLength() * 0.15f; d < pm.getLength(); d += u * 0.05f) {
                pm.getPosTan(d, pos, tan);
                boolean left = ((int) (d / (u * 0.05f))) % 2 == 0;
                smallLeaf(c, p, pos[0], pos[1], u * 0.035f, left ? 140 : 40, Color.argb(190, 30, 86, 38));
            }
            p.setStyle(Paint.Style.STROKE);
        }
        p.setStyle(Paint.Style.FILL);

        // Palm fronds from the corners and sides.
        frond(c, p, -u * 0.02f, h * 0.08f, u * 0.62f, 18, Color.argb(200, 20, 72, 34));
        frond(c, p, w + u * 0.02f, h * 0.14f, u * 0.58f, 160, Color.argb(200, 22, 78, 36));
        frond(c, p, w * 0.45f, -u * 0.04f, u * 0.40f, 70, Color.argb(160, 26, 88, 42));
        frond(c, p, -u * 0.03f, h * 0.72f, u * 0.50f, -25, Color.argb(190, 16, 60, 28));
        frond(c, p, w + u * 0.03f, h * 0.80f, u * 0.55f, 200, Color.argb(190, 16, 62, 30));

        // Ferns and grass along the floor.
        for (int i = 0; i < 14; i++) {
            float x = w * (i + rnd.nextFloat()) / 14f;
            float len = u * (0.10f + rnd.nextFloat() * 0.12f);
            float a = -90 + (rnd.nextFloat() - 0.5f) * 70;
            smallLeaf(c, p, x, h + u * 0.01f, len, a, Color.argb(220, 12, 44 + rnd.nextInt(16), 22));
        }

        // A few motes of light drifting in the beams.
        for (int i = 0; i < 18; i++) {
            float x = w * rnd.nextFloat(), y = h * rnd.nextFloat() * 0.8f;
            p.setColor(Color.argb(40 + rnd.nextInt(40), 250, 236, 150));
            c.drawCircle(x, y, u * (0.003f + rnd.nextFloat() * 0.004f), p);
        }

        // Vignette.
        p.setShader(new android.graphics.RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.75f,
            new int[] { Color.argb(0, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(130, 0, 10, 4) },
            new float[] { 0f, 0.55f, 1f }, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
    }

    /** A palm frond: a curved rib with leaflets along both sides, from (x, y) at angle degrees. */
    private void frond(Canvas c, Paint p, float x, float y, float len, float angle, int color) {
        int saved = c.save();
        c.translate(x, y);
        c.rotate(angle);
        Path rib = new Path();
        rib.moveTo(0, 0);
        rib.quadTo(len * 0.5f, -len * 0.12f, len, len * 0.10f);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(len * 0.02f);
        p.setColor(color);
        c.drawPath(rib, p);
        p.setStyle(Paint.Style.FILL);
        android.graphics.PathMeasure pm = new android.graphics.PathMeasure(rib, false);
        float[] pos = new float[2], tan = new float[2];
        int n = 13;
        for (int i = 1; i <= n; i++) {
            float d = pm.getLength() * i / (n + 1f);
            pm.getPosTan(d, pos, tan);
            float ribAngle = (float) Math.toDegrees(Math.atan2(tan[1], tan[0]));
            float l = len * 0.30f * (1f - 0.6f * i / n);
            smallLeaf(c, p, pos[0], pos[1], l, ribAngle - 55, color);
            smallLeaf(c, p, pos[0], pos[1], l, ribAngle + 55, color);
        }
        c.restoreToCount(saved);
    }

    /** A plain slender leaf (filled), from (x, y), length len, at angle degrees. */
    private void smallLeaf(Canvas c, Paint p, float x, float y, float len, float angle, int color) {
        int saved = c.save();
        c.translate(x, y);
        c.rotate(angle);
        Path leafPath = new Path();
        float wdt = len * 0.22f;
        leafPath.moveTo(0, 0);
        leafPath.quadTo(len * 0.4f, -wdt, len, 0);
        leafPath.quadTo(len * 0.4f, wdt, 0, 0);
        leafPath.close();
        p.setColor(color);
        c.drawPath(leafPath, p);
        c.restoreToCount(saved);
    }

    /** A jungle leaf from (x, y), length len, pointing at angle degrees, with a midrib. */
    private void leaf(Canvas c, float x, float y, float len, float angle, int color) {
        int saved = c.save();
        c.translate(x, y);
        c.rotate(angle);
        float wdt = len * 0.32f;
        path.reset();
        path.moveTo(0, 0);
        path.quadTo(len * 0.35f, -wdt, len, 0);
        path.quadTo(len * 0.35f, wdt, 0, 0);
        path.close();
        paint.setColor(color);
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(len * 0.012f);
        paint.setColor(Color.argb(Color.alpha(color) / 2, 160, 210, 120));
        c.drawLine(0, 0, len * 0.95f, 0, paint);
        for (int i = 1; i <= 4; i++) {
            float vx = len * i * 0.18f;
            c.drawLine(vx, 0, vx + len * 0.12f, -wdt * 0.55f * (1 - i * 0.15f), paint);
            c.drawLine(vx, 0, vx + len * 0.12f, wdt * 0.55f * (1 - i * 0.15f), paint);
        }
        paint.setStyle(Paint.Style.FILL);
        c.restoreToCount(saved);
    }

    /** A wooden board: planks with seams and grain, a dark edge and nails. */
    private void woodPanel(Canvas c, RectF r, float radius, boolean lit) {
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(lg(0, r.top, 0, r.bottom,
            lit ? Color.rgb(186, 124, 64) : WOOD_LIGHT, lit ? Color.rgb(136, 84, 40) : WOOD_DARK));
        c.drawRoundRect(r, radius, radius, paint);
        paint.setShader(null);

        int saved = c.save();
        path.reset();
        path.addRoundRect(r, radius, radius, Path.Direction.CW);
        c.clipPath(path);
        // Planks, about a tenth of the screen tall.
        int planks = Math.max(1, Math.round(r.height() / (unit * 0.1f)));
        float plankH = r.height() / planks;
        paint.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < planks; i++) {
            float top = r.top + i * plankH;
            if (i > 0) {
                paint.setStrokeWidth(unit * 0.005f);
                paint.setColor(WOOD_SEAM);
                c.drawLine(r.left, top, r.right, top, paint);
            }
            // Grain: a couple of long, faint streaks per plank, placed by a stable hash.
            paint.setStrokeWidth(unit * 0.0025f);
            paint.setColor(Color.argb(45, 40, 20, 6));
            int seed = (int) (r.left * 7 + top * 13);
            for (int g = 0; g < 2; g++) {
                float gy = top + plankH * (0.3f + 0.4f * g) + ((seed >> (g * 3)) & 7) * plankH * 0.02f;
                float gx0 = r.left + r.width() * (((seed >> (g * 5)) & 15) / 40f);
                c.drawLine(gx0, gy, gx0 + r.width() * 0.55f, gy + plankH * 0.04f, paint);
            }
        }
        paint.setStyle(Paint.Style.FILL);
        c.restoreToCount(saved);

        // Edge, highlight and corner nails.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.011f);
        paint.setColor(lit ? BANANA : WOOD_EDGE);
        c.drawRoundRect(r, radius, radius, paint);
        float inset = unit * 0.011f;
        tmp.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset);
        paint.setStrokeWidth(unit * 0.004f);
        paint.setColor(WOOD_SHINE);
        c.drawRoundRect(tmp, radius * 0.8f, radius * 0.8f, paint);
        paint.setStyle(Paint.Style.FILL);
        float n = Math.max(radius * 0.55f, unit * 0.022f);
        nail(c, r.left + n, r.top + n);
        nail(c, r.right - n, r.top + n);
        nail(c, r.left + n, r.bottom - n);
        nail(c, r.right - n, r.bottom - n);
    }

    private void nail(Canvas c, float x, float y) {
        float r = unit * 0.008f;
        paint.setColor(Color.rgb(60, 52, 44));
        c.drawCircle(x, y, r, paint);
        paint.setColor(Color.rgb(170, 160, 146));
        c.drawCircle(x - r * 0.25f, y - r * 0.25f, r * 0.45f, paint);
    }

    // Off: the glyphs came out wrong on device. GameFont still loads and logs its metrics so
    // the mapping can be worked out from a log.
    private static final boolean USE_GAME_FONT = false;

    /** Chunky banana-yellow text with a dark outline, DKC style. */
    private void outlined(Canvas c, String s, float x, float y, int fill) {
        if (USE_GAME_FONT && GameFont.ready()) {
            // The game's own pause-screen lettering, decoded from the ROM (GameFont).
            GameFont.draw(c, s, x, y, text, fill, OUTLINE);
            return;
        }
        text.setStyle(Paint.Style.STROKE);
        text.setStrokeWidth(text.getTextSize() * 0.16f);
        text.setStrokeJoin(Paint.Join.ROUND);
        text.setColor(OUTLINE);
        c.drawText(s, x, y, text);
        text.setStyle(Paint.Style.FILL);
        text.setColor(fill);
        c.drawText(s, x, y, text);
    }

    // DK64-style numbers: yellow with a thick red outline edged in dark brown (green with a dark
    // green outline once complete), like the game's HUD and pause-screen counters.
    private static final int DK_RED = Color.rgb(196, 22, 18), DK_EDGE = Color.rgb(48, 6, 2);
    private static final int DK_GREEN_EDGE = Color.rgb(18, 92, 20);

    private void dkNumber(Canvas c, String s, float x, float y, boolean complete) {
        float size = text.getTextSize();
        text.setStyle(Paint.Style.STROKE);
        text.setStrokeJoin(Paint.Join.ROUND);
        text.setStrokeWidth(size * 0.34f);
        text.setColor(DK_EDGE);
        c.drawText(s, x, y, text);
        text.setStrokeWidth(size * 0.22f);
        text.setColor(complete ? DK_GREEN_EDGE : DK_RED);
        c.drawText(s, x, y, text);
        text.setStyle(Paint.Style.FILL);
        text.setColor(complete ? COMPLETE : BANANA);
        c.drawText(s, x, y, text);
    }

    /**
     * An action button as the end of a DK barrel: round-ended, end-grain staves, a thick iron
     * hoop round the rim; it glows when lit (pressed, gun out, camera up).
     */
    private void barrelEnd(Canvas c, RectF r, boolean lit) {
        float rad = r.height() * 0.45f;
        paint.setStyle(Paint.Style.FILL);
        if (lit) {
            paint.setColor(Color.argb(90, 255, 224, 112));
            tmp2.set(r.left - unit * 0.012f, r.top - unit * 0.012f, r.right + unit * 0.012f, r.bottom + unit * 0.012f);
            c.drawRoundRect(tmp2, rad + unit * 0.012f, rad + unit * 0.012f, paint);
        }
        paint.setAlpha(255);
        paint.setShader(new android.graphics.RadialGradient(r.centerX(), r.centerY(), Math.max(r.width(), r.height()) * 0.7f,
            lit ? Color.rgb(212, 146, 76) : Color.rgb(190, 126, 62), lit ? Color.rgb(120, 70, 28) : Color.rgb(104, 58, 20), Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, paint);
        paint.setShader(null);
        // End grain: the staves' joins.
        int saved = c.save();
        path.reset();
        path.addRoundRect(r, rad, rad, Path.Direction.CW);
        c.clipPath(path);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.003f);
        paint.setColor(Color.argb(110, 60, 30, 8));
        for (int i = 1; i < 5; i++) {
            float x = r.left + r.width() * i / 5f;
            c.drawLine(x, r.top, x, r.bottom, paint);
        }
        c.restoreToCount(saved);
        // The iron hoop.
        float hoop = r.height() * 0.07f;
        tmp2.set(r.left + hoop / 2, r.top + hoop / 2, r.right - hoop / 2, r.bottom - hoop / 2);
        paint.setStrokeWidth(hoop);
        paint.setColor(Color.rgb(74, 74, 82));
        c.drawRoundRect(tmp2, rad - hoop / 2, rad - hoop / 2, paint);
        paint.setStrokeWidth(hoop * 0.3f);
        paint.setColor(Color.argb(90, 255, 255, 255));
        tmp2.set(r.left + hoop * 0.6f, r.top + hoop * 0.6f, r.right - hoop * 0.6f, r.bottom - hoop * 0.6f);
        c.drawRoundRect(tmp2, rad - hoop * 0.6f, rad - hoop * 0.6f, paint);
        paint.setStrokeWidth(unit * 0.004f);
        paint.setColor(Color.rgb(32, 32, 36));
        c.drawRoundRect(r, rad, rad, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /** A DK barrel (front view) filling r: bulging staves, two iron hoops. */
    private void barrel(Canvas c, RectF r, boolean lit, boolean locked, int litColor) {
        barrel(c, r, lit, locked, litColor, false);
    }

    /**
     * strong: the Kong you're playing as. A thick outline in the Kong's colour with a glow;
     * a Kong you're only looking at gets a thinner outline and no glow.
     */
    private void barrel(Canvas c, RectF r, boolean lit, boolean locked, int litColor, boolean strong) {
        float bulge = r.width() * 0.07f;
        path.reset();
        path.moveTo(r.left + bulge, r.top);
        path.lineTo(r.right - bulge, r.top);
        path.quadTo(r.right + bulge, r.centerY(), r.right - bulge, r.bottom);
        path.lineTo(r.left + bulge, r.bottom);
        path.quadTo(r.left - bulge, r.centerY(), r.left + bulge, r.top);
        path.close();
        paint.setStyle(Paint.Style.FILL);
        if (locked) {
            paint.setColor(Color.rgb(58, 56, 52));
        } else {
            paint.setAlpha(255);
            paint.setShader(new LinearGradient(r.left, 0, r.right, 0,
                new int[] { WOOD_DARK, lit ? Color.rgb(196, 132, 66) : WOOD_LIGHT, WOOD_DARK }, null, Shader.TileMode.CLAMP));
        }
        c.drawPath(path, paint);
        paint.setShader(null);

        // Staves.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.003f);
        paint.setColor(locked ? Color.rgb(44, 42, 40) : WOOD_SEAM);
        for (int i = 1; i < 4; i++) {
            float x = r.left + r.width() * i / 4f;
            c.drawLine(x, r.top, x, r.bottom, paint);
        }
        // Hoops.
        paint.setStrokeWidth(r.height() * 0.07f);
        // (Each Kong's barrel has hoops in its colour.)
        paint.setColor(locked ? Color.rgb(72, 72, 72) : darker(litColor));
        float h1 = r.top + r.height() * 0.17f, h2 = r.bottom - r.height() * 0.17f;
        c.drawLine(r.left + bulge * 0.2f, h1, r.right - bulge * 0.2f, h1, paint);
        c.drawLine(r.left + bulge * 0.2f, h2, r.right - bulge * 0.2f, h2, paint);
        // Outline (the Kong's colour when selected).
        if (lit && strong) {
            paint.setStrokeWidth(unit * 0.036f);
            paint.setColor(litColor);
            paint.setAlpha(70);
            c.drawPath(path, paint);
            paint.setStrokeWidth(unit * 0.022f);
            paint.setAlpha(120);
            c.drawPath(path, paint);
            paint.setAlpha(255);
        }
        paint.setStrokeWidth(unit * (lit ? (strong ? 0.013f : 0.006f) : 0.007f));
        paint.setColor(lit ? litColor : (locked ? Color.rgb(34, 34, 34) : WOOD_EDGE));
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /**
     * First-person view: a round badge (like the item badges) with the game's aiming
     * crosshair, and a small wooden tag naming it.
     */
    private void drawFirstPersonButton(Canvas c) {
        boolean pressed = moves.running == TouchMoves.Move.FIRST_PERSON || state.firstPerson;
        boolean enabled = !moves.greyed(TouchMoves.Move.FIRST_PERSON);
        int saved = c.saveLayerAlpha(fpX - fpR * 1.1f, fpY - fpR * 1.1f, fpX + fpR * 1.1f, fpY + fpR * 1.1f, enabled ? 255 : 90);
        float r = fpR * 0.92f;
        float cy = fpY - fpR * 0.08f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(OUTLINE);
        c.drawCircle(fpX, cy, r, paint);
        int top = pressed ? Color.rgb(120, 200, 230) : Color.rgb(70, 150, 190);
        int bottom = pressed ? Color.rgb(40, 120, 160) : Color.rgb(24, 80, 120);
        paint.setAlpha(255);
        paint.setShader(lg(0, cy - r, 0, cy + r, top, bottom));
        c.drawCircle(fpX, cy, r * 0.87f, paint);
        paint.setShader(null);
        paint.setColor(Color.argb(60, 255, 255, 255));
        tmp2.set(fpX - r * 0.55f, cy - r * 0.8f, fpX + r * 0.55f, cy - r * 0.12f);
        c.drawOval(tmp2, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.006f);
        paint.setColor(pressed ? BANANA : Color.argb(140, 255, 255, 255));
        c.drawCircle(fpX, cy, r * 0.87f, paint);
        paint.setStyle(Paint.Style.FILL);
        if (!RomIcons.draw(c, RomIcons.crosshair, fpX, cy, r * 0.62f)) {
            DkIcons.eye(c, fpX, cy, r * 0.5f);
        }
        // Name tag across the bottom.
        tmp.set(fpX - fpR * 0.78f, fpY + fpR * 0.58f, fpX + fpR * 0.78f, fpY + fpR * 0.98f);
        tagPlate(c, tmp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(fitText("1st Person", tmp.width() * 0.84f, tmp.height() * 0.66f));
        outlined(c, "1st Person", tmp.centerX(), tmp.centerY() + text.getTextSize() * 0.36f, CREAM);
        c.restoreToCount(saved);
    }

    private void drawHealth(Canvas c) {
        text.setTextAlign(Paint.Align.LEFT);
        if (!state.inGame()) {
            String hint = "Start a game to see health";
            float hintX = healthX - melonR;
            text.setTextSize(fitText(hint, tabRects[tabCount - 1].right - hintX, melonR * 0.55f));
            outlined(c, hint, hintX, healthY + melonR * 0.2f, CREAM);
            return;
        }
        // A hit shakes the melon that lost a quarter; healing makes the one that gained pulse.
        Integer before = lastValue.put("health", state.health);
        if (before != null && before != state.health) {
            healthHurt = state.health < before;
            healthMelon = Math.max(0, Math.min(state.melons - 1, (healthHurt ? state.health : state.health - 1) / 4));
            startAnim("melon");
        }
        float hp = animProgress("melon", MELON_MS);
        float x = healthX;
        int remaining = state.health;
        for (int i = 0; i < state.melons; i++) {
            int saved = c.save();
            idleSway(c, x, healthY, melonR, i * 211);   // a gentle bob, all the time
            if (hp >= 0 && i == healthMelon) {
                if (healthHurt) {
                    c.translate((float) Math.sin(hp * Math.PI * 6) * melonR * 0.18f * (1 - hp), 0);
                } else {
                    float pulse = 1f + 0.25f * (float) Math.sin(Math.PI * hp);
                    c.scale(pulse, pulse, x, healthY);
                }
            }
            drawMelon(c, x, healthY, melonR, Math.max(0, Math.min(4, remaining)));
            c.restoreToCount(saved);
            remaining -= 4;
            x += melonR * 2.4f;
        }
    }

    /**
     * One health melon, as the game's HUD and pause screen show it (code_10D2D0.c): the full
     * melon drawn faintly, the remaining quarters on top. Falls back to our own drawing.
     */
    private void drawMelon(Canvas c, float cx, float cy, float r, int quarters) {
        Bitmap full = RomIcons.healthMelon[3];
        if (full == null) {
            DkIcons.melon(c, cx, cy, r, quarters);
            return;
        }
        int faint = c.saveLayerAlpha(cx - r * 1.2f, cy - r * 1.2f, cx + r * 1.2f, cy + r * 1.2f, 80);
        RomIcons.draw(c, full, cx, cy, r);
        c.restoreToCount(faint);
        if (quarters > 0) {
            RomIcons.draw(c, RomIcons.healthMelon[quarters - 1], cx, cy, r);
        }
    }

    // ------------------------------------------------------------------------------
    // Event animations: played once when something changes, then still
    // ------------------------------------------------------------------------------

    private static final long IDLE_FRAME_MS = 50, IDLE_PERIOD_MS = 3200, WIGGLE_MS = 900;

    /**
     * Applies a slow, small bob and tilt to the canvas around (x, y) for an item icon, each
     * icon out of step with the others (by {@code seed}) so they don't move in unison.
     */
    private void idleSway(Canvas c, float x, float y, float r, int seed) {
        long now = android.os.SystemClock.uptimeMillis();
        double t = 2 * Math.PI * ((now + (seed & 0x7FFF) * 37L) % IDLE_PERIOD_MS) / IDLE_PERIOD_MS;
        c.translate(0, (float) Math.sin(t) * r * 0.06f);
        c.rotate((float) Math.sin(t * 0.5 + 1.3) * 5f, x, y);
    }

    private static final long SPIN_MS = 520, MELON_MS = 420, SQUASH_MS = 160, BUMP_MS = 300, HOP_MS = 360;
    private final java.util.HashMap<String, Long> animStart = new java.util.HashMap<>();
    private final java.util.HashMap<String, Integer> lastValue = new java.util.HashMap<>();
    private boolean animating;      // some animation is running: keep redrawing
    private boolean healthHurt;
    private int healthMelon;

    private void startAnim(String key) {
        animStart.put(key, android.os.SystemClock.uptimeMillis());
        postInvalidateOnAnimation();
    }

    /** 0..1 through the animation, or -1 when it isn't running. */
    private float animProgress(String key, long durationMs) {
        Long start = animStart.get(key);
        if (start == null) {
            return -1f;
        }
        float p = (android.os.SystemClock.uptimeMillis() - start) / (float) durationMs;
        if (p >= 1f) {
            animStart.remove(key);
            return -1f;
        }
        animating = true;
        return p;
    }

    /** Starts the animation when a watched value changes (not the first time it's seen). */
    // Only when the value goes up (collecting one, not spending it).
    private void watchUp(String key, int value, String animKey) {
        Integer before = lastValue.put(key, value);
        if (before != null && value > before) {
            startAnim(animKey);
        }
    }

    private void watch(String key, int value, String animKey) {
        Integer before = lastValue.put(key, value);
        if (before != null && before != value) {
            startAnim(animKey);
        }
    }

    private void drawTabs(Canvas c) {
        int shown = displayedKong();
        int playing = state.inGame() ? playingKong() : -1;   // in a Tag Barrel: the one you'd tag to
        text.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < tabCount; i++) {
            // Barrels keep a barrel's proportions however wide the tab is.
            RectF t = tabRects[i];
            float bw = Math.min(t.width(), t.height() * 0.95f);
            RectF r = barrelRect;
            r.set(t.centerX() - bw / 2, t.top, t.centerX() + bw / 2, t.bottom);
            boolean locked = isLocked(i);
            // The Kong you're playing as stands out most; one you're only looking at
            // (tapped, with Touch Kong Swap off) gets a lighter outline.
            boolean isPlaying = i == playing;
            boolean lit = !locked && (i == shown || isPlaying);
            float hop = animProgress("tab" + i, HOP_MS);
            int tabSaved = c.save();
            if (hop >= 0) {
                c.translate(0, -(float) Math.sin(Math.PI * hop) * r.height() * 0.14f);
            }
            barrel(c, r, lit, locked, i < KONG_COLORS.length ? KONG_COLORS[i] : BANANA,
                isPlaying || (playing < 0 && i == shown));
            if (locked) {
                c.restoreToCount(tabSaved);
                continue; // Greyed out, no face or name, until the Kong is freed.
            }
            float faceR = Math.min(r.height(), r.width()) * 0.36f;
            if (i == SHARED_TAB) {
                // Shared collectibles: a banana fairy (or a golden banana) on the barrel.
                Bitmap icon = RomIcons.fairy != null ? RomIcons.fairy : RomIcons.goldenBanana;
                if (!RomIcons.draw(c, icon, r.centerX(), r.centerY(), faceR)) {
                    DkIcons.banana(c, r.centerX(), r.centerY(), faceR * 0.8f);
                }
                c.restoreToCount(tabSaved);
                continue;
            }
            Bitmap face = RomIcons.of(RomIcons.face, i);
            if (face != null) {
                tmp.set(r.centerX() - faceR, r.centerY() - faceR, r.centerX() + faceR, r.centerY() + faceR);
                path.reset();
                path.addOval(tmp, Path.Direction.CW);
                int saved = c.save();
                c.clipPath(path);
                RomIcons.draw(c, face, r.centerX(), r.centerY(), faceR);
                c.restoreToCount(saved);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(unit * 0.005f);
                paint.setColor(lit ? BANANA : WOOD_EDGE);
                c.drawOval(tmp, paint);
                paint.setStyle(Paint.Style.FILL);
            } else {
                text.setTextSize(fitText(KONG_SHORT[i], r.width() * 0.8f, r.height() * 0.3f));
                outlined(c, KONG_SHORT[i], r.centerX(), r.centerY() + text.getTextSize() * 0.35f, KONG_COLORS[i]);
            }
            if (i == playing) {
                // A little banana marks the Kong you're playing.
                DkIcons.banana(c, r.right - r.width() * 0.16f, r.top + r.height() * 0.17f, r.height() * 0.14f);
            }
            c.restoreToCount(tabSaved);
        }
    }

    /** One line of the collectibles panel. total < 0: just a count (no "of"). */
    private static final class Row {
        final String label;
        final Bitmap icon;
        final int fallback;   // drawn icon if the ROM one is missing: 0 banana, 1 coin, 2 star
        final int have, total;
        int color = Color.rgb(90, 160, 60);

        Row(String label, Bitmap icon, int fallback, int have, int total) {
            this.label = label;
            this.icon = icon;
            this.fallback = fallback;
            this.have = have;
            this.total = total;
        }
    }

    /** The level the location bar is on, or -1 for the whole game. */
    private int shownLevel() {
        return state.level < 0 ? -1 : state.level;
    }

    private static Row colored(Row r, int color) {
        r.color = color;
        return r;
    }

    private java.util.List<Row> rowsFor(int tab, int level) {
        java.util.List<Row> rows = new java.util.ArrayList<>();
        boolean all = level < 0;
        if (tab == SHARED_TAB) {
            int[][][] lists = { GameState.FAIRY_FLAGS, GameState.CROWN_FLAGS, GameState.KEY_FLAGS, GameState.RAINBOW_COIN_FLAGS };
            int[] colors = { Color.rgb(226, 90, 170), Color.rgb(200, 60, 50), Color.rgb(70, 110, 200), Color.rgb(130, 70, 200) };
            String[] labels = { "Banana Fairies", "Battle Crowns", "Boss Keys", "Rainbow Coins" };
            Bitmap[] icons = { RomIcons.fairy, RomIcons.crown, RomIcons.key, RomIcons.rainbowCoin };
            for (int i = 0; i < lists.length; i++) {
                int have = 0, total = 0;
                for (int l = 0; l < GameState.LEVELS; l++) {
                    if ((all && state.levelReached(l)) || l == level) {
                        have += state.countFlags(lists[i][l]);
                        total += lists[i][l].length;
                    }
                }
                rows.add(colored(new Row(labels[i], icons[i], 2, have, total), colors[i]));
            }
            if (all) {
                int golden = 0;
                for (int k = 0; k < state.kongCount(); k++) {
                    golden += state.kongs[k].goldenBananas;
                }
                rows.add(0, colored(new Row("Golden Bananas", RomIcons.goldenBanana, 0, golden, state.goldenBananaTotal()), Color.rgb(60, 150, 60)));
            }
            return rows;
        }

        GameState.Kong kong = state.kongs[tab];
        int golden = 0, goldenTotal = 0, coloured = 0, colouredTotal = 0;
        int prints = 0, printsTotal = 0, medals = 0, medalsTotal = 0;
        for (int l = 0; l < GameState.LEVELS; l++) {
            if (!all && l != level) {
                continue;
            }
            if (all && !state.levelReached(l)) {
                continue;   // places not reached yet don't count towards the totals
            }
            golden += state.goldenByLevel[tab][l];
            coloured += state.colouredByLevel[tab][l];
            goldenTotal += l <= GameState.ISLES ? GameState.goldenBananasPerLevel(tab) : 0;   // levels and Isles
            colouredTotal += l < GameState.ISLES ? GameState.bananasPerLevel(tab) : 0;        // levels
            int bp = state.blueprint(tab, l), md = GameState.medalFlag(tab, l);
            if (bp >= 0) {
                printsTotal++;
                prints += bp;
            }
            if (md >= 0) {
                medalsTotal++;
                medals += state.flag(md) ? 1 : 0;
            }
        }
        if (all) {
            // Includes the odd one out (Rareware) where the per-level split doesn't.
            golden = kong.goldenBananas;
            coloured = kong.colouredBananas;
        }
        rows.add(colored(new Row("Golden Bananas", RomIcons.goldenBanana, 0, golden, goldenTotal), Color.rgb(60, 150, 60)));
        rows.add(colored(new Row("Bananas", RomIcons.of(RomIcons.banana, tab), 0, coloured, colouredTotal), KONG_COLORS[tab]));
        rows.add(colored(new Row("Blueprints", RomIcons.of(RomIcons.blueprintByKong, tab) != null ? RomIcons.of(RomIcons.blueprintByKong, tab) : RomIcons.blueprint, 2, prints, printsTotal), Color.rgb(60, 120, 200)));
        rows.add(colored(new Row("Banana Medals", RomIcons.of(RomIcons.medalByKong, tab), 2, medals, medalsTotal), darker(KONG_COLORS[tab])));
        rows.add(colored(new Row("Coins", RomIcons.of(RomIcons.coin, tab), 1, kong.coins, -1), darker(KONG_COLORS[tab])));
        return rows;
    }

    /**
     * Collectibles as a grid of round badges with wooden value tags, in the style of DKC
     * Returns 3D's item screen: a wooden frame around a dark inset board.
     */
    private static final long PANEL_OPEN_MS = 340;

    private void drawKongPanel(Canvas c) {
        int tab = displayedKong();
        // Switching Kongs: the panel grows out of that Kong's barrel...
        watch("panelTab", tab, "panelOpen");
        // ...and when you go to another level (DK Isles into Jungle Japes, say).
        watch("panelLevel", shownLevel(), "panelOpen");
        float open = animProgress("panelOpen", PANEL_OPEN_MS);
        // The frame and the level's name stay where they are; only the counts grow out of the
        // Kong's barrel.
        float rowsTop = drawKongPanelFrame(c);
        if (open < 0f || tab < 0 || tab >= tabRects.length) {
            drawKongPanelRows(c, tab, rowsTop);
            return;
        }
        RectF p = panelRect;
        float e = backOut(open);
        float fromX = tabRects[tab].centerX(), fromY = tabRects[tab].centerY();
        float x = fromX + (p.centerX() - fromX) * e, y = fromY + (p.centerY() - fromY) * e;
        float scale = 0.12f + 0.88f * e;
        int alpha = Math.round(255 * Math.min(1f, open * 3f));
        int saved = c.saveLayerAlpha(null, alpha);
        c.translate(x, y);
        c.scale(scale, scale);
        c.translate(-p.centerX(), -p.centerY());
        drawKongPanelRows(c, tab, rowsTop);
        c.restoreToCount(saved);
    }

    /** The panel's wooden frame, dark board and level name; returns where the counts start. */
    private float drawKongPanelFrame(Canvas c) {
        RectF p = panelRect;
        woodPanel(c, p, unit * 0.03f, false);

        // Dark inset board.
        float frame = unit * 0.035f;
        RectF board = boardRect;
        board.set(p.left + frame, p.top + frame, p.right - frame, p.bottom - frame);
        float br = unit * 0.02f;
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(lg(0, board.top, 0, board.bottom, Color.rgb(46, 26, 12), Color.rgb(70, 40, 18)));
        c.drawRoundRect(board, br, br, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.008f);
        paint.setColor(Color.rgb(30, 16, 6));
        c.drawRoundRect(board, br, br, paint);
        paint.setStyle(Paint.Style.FILL);

        // The level the counts are for, as a title across the top of the board.
        int level = shownLevel();
        float titleH = 0;
        if (level >= 0 && level < GameState.LEVEL_NAMES.length) {
            titleH = Math.min(board.height() * 0.2f, unit * 0.085f);
            String title = GameState.LEVEL_NAMES[level];
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(fitText(title, board.width() * 0.8f, titleH * 0.62f));
            outlined(c, title, board.centerX(), board.top + titleH * 0.6f + text.getTextSize() * 0.36f, BANANA);
        }
        return board.top + titleH;
    }

    /** The counts, as badges with tags, in two columns under the level name. */
    private void drawKongPanelRows(Canvas c, int tab, float rowsTop) {
        RectF board = boardRect;
        java.util.List<Row> rows = rowsFor(tab, shownLevel());
        rows.removeIf(r -> r.total == 0);   // nothing of that kind here (e.g. bananas in Helm)
        rows.removeIf(r -> r.label.equals("Coins"));   // shown under Carrying

        int cols = 2;
        int lines = (rows.size() + cols - 1) / cols;
        float cellW = board.width() / cols;
        float cellH = (board.bottom - rowsTop) / Math.max(lines, 1);
        float badgeR = Math.min(cellH * 0.34f, cellW * 0.17f);
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            float cx = board.left + (i % cols) * cellW, cy = rowsTop + (i / cols) * cellH + cellH / 2;
            float bx = cx + cellW * 0.08f + badgeR;
            String value = r.total < 0 ? String.valueOf(r.have) : r.have + "/" + r.total;
            boolean complete = r.total > 0 && r.have >= r.total;
            // Tag first, so the badge overlaps its left end.
            tmp.set(bx + badgeR * 0.4f, cy - badgeR * 0.55f, cx + cellW * 0.93f, cy + badgeR * 0.55f);
            tag(c, tmp, value, complete);
            // Spins once (like the item in the game) when its count changes.
            String spinKey = "spin" + tab + r.label;
            watchUp("row" + tab + ":" + shownLevel() + ":" + r.label, r.have, spinKey);
            float spin = animProgress(spinKey, SPIN_MS);
            if (spin >= 0) {
                int saved = c.save();
                float pop = 1f + 0.18f * (float) Math.sin(Math.PI * spin);
                if (RomIcons.hasAnimation(r.icon)) {
                    c.scale(pop, pop, bx, cy);   // the game's own spin frames (iconFrame)
                } else {
                    float sx = (float) Math.cos(2 * Math.PI * spin);
                    c.scale(Math.abs(sx) < 0.08f ? 0.08f : sx * pop, pop, bx, cy);
                }
                iconSpin = spin;
                badge(c, bx, cy, badgeR, r);
                iconSpin = -1f;
                c.restoreToCount(saved);
            } else {
                badge(c, bx, cy, badgeR, r);
            }
        }
    }

    /** The item's icon on its own (no badge), fitted into a square of radius r. */
    private void itemIcon(Canvas c, float x, float y, float r, Row row) {
        drawItemIcon(c, x, y, r, row);
    }

    // Collecting one (the count going up): the whole spin, once (iconSpin = its progress, set
    // around the draw; -1 otherwise). Otherwise, in game, a slow sway over a few frames either
    // side of the front, each item a little out of step with the next, so they look solid.
    private float iconSpin = -1f;

    private Bitmap iconFrame(Row row) {
        if (row.icon == null) {
            return null;
        }
        if (state.inGame()) {
            RomIcons.ensureAnimations();
        }
        if (iconSpin >= 0) {
            return RomIcons.spin(row.icon, iconSpin);
        }
        return row.icon;   // (still between collections)
    }

    private void drawItemIcon(Canvas c, float x, float y, float r, Row row) {
        if (!RomIcons.draw(c, iconFrame(row), x, y, r)) {
            switch (row.fallback) {
                case 0: DkIcons.banana(c, x, y, r * 0.85f); break;
                case 1: DkIcons.coin(c, x, y, r * 0.8f); break;
                case 3: crystal(c, x, y, r * 0.85f); break;
                default: DkIcons.star(c, x, y, r * 0.85f); break;
            }
        }
    }

    /** A round coloured badge with the item's icon. */
    private void badge(Canvas c, float x, float y, float r, Row row) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(OUTLINE);
        c.drawCircle(x, y, r, paint);
        int base = row.color;
        paint.setAlpha(255);
        paint.setShader(lg(0, y - r, 0, y + r, lighten(base), base));
        c.drawCircle(x, y, r * 0.86f, paint);
        paint.setShader(null);
        // Gloss.
        paint.setColor(Color.argb(70, 255, 255, 255));
        tmp2.set(x - r * 0.55f, y - r * 0.78f, x + r * 0.55f, y - r * 0.1f);
        c.drawOval(tmp2, paint);
        if (!RomIcons.draw(c, iconFrame(row), x, y, r * 0.62f)) {
            switch (row.fallback) {
                case 0: DkIcons.banana(c, x, y, r * 0.55f); break;
                case 1: DkIcons.coin(c, x, y, r * 0.5f); break;
                case 3: crystal(c, x, y, r * 0.55f); break;
                default: DkIcons.star(c, x, y, r * 0.55f); break;
            }
        }
    }

    /** A crystal coconut: a faceted pink gem. */
    private void crystal(Canvas c, float x, float y, float r) {
        path.reset();
        path.moveTo(x, y - r);
        path.lineTo(x + r * 0.75f, y - r * 0.2f);
        path.lineTo(x, y + r);
        path.lineTo(x - r * 0.75f, y - r * 0.2f);
        path.close();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.rgb(255, 190, 235));
        c.drawPath(path, paint);
        paint.setColor(Color.rgb(230, 120, 200));
        path.reset();
        path.moveTo(x, y - r);
        path.lineTo(x + r * 0.75f, y - r * 0.2f);
        path.lineTo(x, y + r);
        path.close();
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(r * 0.14f);
        paint.setColor(OUTLINE);
        path.reset();
        path.moveTo(x, y - r);
        path.lineTo(x + r * 0.75f, y - r * 0.2f);
        path.lineTo(x, y + r);
        path.lineTo(x - r * 0.75f, y - r * 0.2f);
        path.close();
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /** An orange wooden plate (the item tags and the first-person label). */
    private void tagPlate(Canvas c, RectF r) {
        float rad = r.height() * 0.3f;
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(lg(0, r.top, 0, r.bottom, Color.rgb(240, 150, 50), Color.rgb(184, 96, 26)));
        c.drawRoundRect(r, rad, rad, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.006f);
        paint.setColor(OUTLINE);
        c.drawRoundRect(r, rad, rad, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /** An orange wooden tag with a value on it. */
    private void tag(Canvas c, RectF r, String value, boolean complete) {
        float rad = r.height() * 0.3f;
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        // A pale tag (the DK numbers' red outline reads best on it); a little golden once complete.
        paint.setShader(lg(0, r.top, 0, r.bottom,
            complete ? Color.rgb(255, 236, 150) : Color.rgb(252, 240, 210),
            complete ? Color.rgb(232, 196, 90) : Color.rgb(226, 204, 160)));
        c.drawRoundRect(r, rad, rad, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(unit * 0.0025f);
        paint.setColor(Color.argb(70, 90, 40, 6));
        c.drawLine(r.left + rad, r.top + r.height() * 0.3f, r.right - rad, r.top + r.height() * 0.34f, paint);
        c.drawLine(r.left + rad * 2, r.top + r.height() * 0.72f, r.right - rad * 1.5f, r.top + r.height() * 0.7f, paint);
        paint.setStrokeWidth(unit * 0.007f);
        paint.setColor(OUTLINE);
        c.drawRoundRect(r, rad, rad, paint);
        paint.setStyle(Paint.Style.FILL);
        text.setTextAlign(Paint.Align.CENTER);
        float textLeft = r.left + r.height() * 0.55f;   // clear of the badge
        text.setTextSize(fitText(value, r.right - textLeft - rad, r.height() * 0.68f));
        dkNumber(c, value, (textLeft + r.right) / 2, r.centerY() + text.getTextSize() * 0.36f, complete);
    }

    private static int darker(int color) {
        return Color.rgb(((color >> 16) & 0xFF) * 3 / 5, ((color >> 8) & 0xFF) * 3 / 5, (color & 0xFF) * 3 / 5);
    }

    private static int lighten(int color) {
        int r = Math.min(255, ((color >> 16) & 0xFF) + 70);
        int g = Math.min(255, ((color >> 8) & 0xFF) + 70);
        int b = Math.min(255, (color & 0xFF) + 70);
        return Color.rgb(r, g, b);
    }

        /** A chunky outlined triangle pointing left (dir -1) or right (dir 1). */
    private void arrow(Canvas c, float cx, float cy, float r, int dir) {
        path.reset();
        path.moveTo(cx + dir * r, cy);
        path.lineTo(cx - dir * r * 0.7f, cy - r);
        path.lineTo(cx - dir * r * 0.7f, cy + r);
        path.close();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(BANANA);
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(r * 0.25f);
        paint.setColor(OUTLINE);
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private static final long ICON_FLIP_MS = 420;
    private int flipFromKong = GameState.DK;

    // The controller button each action is bound to (one press, Configure Inputs), shown in the
    // button's corner as the in-game prompts draw it; nothing when it isn't bound. Re-read every
    // 2 s (the menu can change it).
    private String[] buttonIcons = { "", "", "", "", "", "" };
    private long buttonIconsAt = -10000;

    private String actionIcon(TouchMoves.Move move) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - buttonIconsAt > 2000) {
            buttonIconsAt = now;
            String[] g = GameState.buttonIcons();
            if (!java.util.Arrays.equals(g, buttonIcons)) {
                buttonIcons = g;
                postInvalidate();
            }
        }
        switch (move) {
            case INSTRUMENT: return buttonIcons[2];
            case CAMERA: return buttonIcons[3];
            case WEAPON: return buttonIcons[4];
            case ORANGE: return buttonIcons[5];
            default: return "";
        }
    }

    // The button picture in the button's top-right corner.
    private void drawActionIcon(Canvas c, RectF r, String icon) {
        float size = r.height() * 0.22f;
        ButtonIcons.draw(c, getContext(), icon, r.right - size * 0.85f, r.top + size * 0.85f, size, 150);
    }

    private void drawActions(Canvas c) {
        int kong = playingKong();
        // Swapping Kongs, the gun and instrument icons flip over to the new Kong's.
        Integer before = lastValue.get("actionKong");
        watch("actionKong", kong, "iconFlip");
        if (before != null && before != kong) {
            flipFromKong = before;
        }
        float flip = animProgress("iconFlip", ICON_FLIP_MS);
        boolean known = state.inGame();
        GameState.Kong k = state.kongs[kong];
        String[] counts = new String[4];
        for (int i = 0; i < 4; i++) {
            int n;
            switch (ACTIONS[i]) {
                case ORANGE: n = state.oranges; break;
                case WEAPON: n = state.ammo; break;
                case INSTRUMENT: n = k.instrumentEnergy; break;
                default: n = state.film; break;
            }
            counts[i] = known ? String.valueOf(n) : "";
        }

        for (int i = 0; i < 4; i++) {
            TouchMoves.Move move = ACTIONS[i];
            RectF r = actionRects[i];
            if (!owned(move)) {
                // Not bought yet: just an empty notch in the wood.
                paint.setColor(Color.argb(70, 0, 0, 0));
                c.drawRoundRect(r, r.height() * 0.18f, r.height() * 0.18f, paint);
                continue;
            }
            // The gun and camera buttons stay lit while the gun is out / the camera is up.
            boolean pressed = moves.running == move || (move == TouchMoves.Move.WEAPON && state.gunOut)
                || (move == TouchMoves.Move.CAMERA && state.camera);
            boolean enabled = !moves.greyed(move);

            int saved = c.saveLayerAlpha(r.left - unit * 0.02f, r.top - unit * 0.02f,
                r.right + unit * 0.02f, r.bottom + unit * 0.02f, enabled ? 255 : 90);
            float squash = animProgress("squash" + move, SQUASH_MS);
            if (squash >= 0) {
                float sq = 1f - 0.08f * (float) Math.sin(Math.PI * squash);
                c.scale(sq, sq, r.centerX(), r.centerY());
            }
            woodPanel(c, r, r.height() * 0.18f, pressed);

            // Icon, with the count beside it.
            boolean hasCount = !counts[i].isEmpty();
            float iconR = Math.min(r.height() * 0.36f, r.width() * (hasCount ? 0.22f : 0.3f));
            float iconX = r.centerX();
            float countSize = 0f, countGap = iconR * 0.3f;
            if (hasCount) {
                // The item and its count side by side, close together, centred on the button.
                text.setTextAlign(Paint.Align.LEFT);
                countSize = fitText("000", r.width() * 0.42f, r.height() * 0.36f);
                text.setTextSize(countSize);
                float group = iconR * 2f + countGap + textWidth(counts[i]);
                iconX = r.centerX() - group / 2f + iconR;
            }
            float iconY = r.centerY();
            // Picking more up (the count going up): the item spins once, like the collectibles
            // (the game's own spin frames where it has them, otherwise a turn round).
            if (hasCount) {
                watchUp("spincount" + move, parseCount(counts[i]), "spin" + move);
            }
            int iconSaved = c.save();
            float spinMove = animProgress("spin" + move, SPIN_MS);
            int iconKong = kong;
            if (flip >= 0 && (move == TouchMoves.Move.WEAPON || move == TouchMoves.Move.INSTRUMENT)) {
                // Turns edge-on, then the other Kong's side comes round.
                float sx = (float) Math.cos(Math.PI * flip);
                iconKong = flip < 0.5f ? flipFromKong : kong;
                c.scale(Math.max(Math.abs(sx), 0.04f), 1f + 0.12f * (float) Math.sin(Math.PI * flip), iconX, iconY);
            }
            Bitmap still;
            switch (move) {
                case WEAPON: still = RomIcons.of(RomIcons.weapon, iconKong); break;
                case ORANGE: still = RomIcons.orange; break;
                case INSTRUMENT: still = RomIcons.of(RomIcons.instrument, iconKong); break;
                default: still = RomIcons.film; break;
            }
            Bitmap shown = still;
            if (spinMove >= 0) {
                float pop = 1f + 0.18f * (float) Math.sin(Math.PI * spinMove);
                if (state.inGame()) {
                    RomIcons.ensureAnimations();
                }
                if (RomIcons.hasAnimation(still)) {
                    shown = RomIcons.spin(still, spinMove);
                    c.scale(pop, pop, iconX, iconY);
                } else {
                    float sx = (float) Math.cos(2 * Math.PI * spinMove);
                    c.scale(Math.abs(sx) < 0.08f ? 0.08f : sx * pop, pop, iconX, iconY);
                }
            }
            switch (move) {
                case WEAPON:
                    if (!RomIcons.draw(c, shown, iconX, iconY, iconR)) {
                        DkIcons.weapon(c, iconKong, iconX, iconY, iconR);
                    }
                    break;
                case ORANGE:
                    if (!RomIcons.draw(c, shown, iconX, iconY, iconR)) {
                        DkIcons.orange(c, iconX, iconY, iconR);
                    }
                    break;
                case INSTRUMENT:
                    if (!RomIcons.draw(c, shown, iconX, iconY, iconR)) {
                        DkIcons.instrument(c, iconKong, iconX, iconY, iconR);
                    }
                    break;
                default:
                    if (!RomIcons.draw(c, shown, iconX, iconY, iconR)) {
                        DkIcons.camera(c, iconX, iconY, iconR);
                    }
                    break;
            }
            c.restoreToCount(iconSaved);
            if (hasCount) {
                float countLeft = iconX + iconR + countGap;
                text.setTextAlign(Paint.Align.LEFT);
                text.setTextSize(countSize);
                // The count bumps when it changes (an orange thrown, ammo used or picked up).
                watch("count" + move, parseCount(counts[i]), "bump" + move);
                float bump = animProgress("bump" + move, BUMP_MS);
                int countSaved = c.save();
                if (bump >= 0) {
                    float grow = 1f + 0.3f * (float) Math.sin(Math.PI * bump);
                    c.scale(grow, grow, countLeft + textWidth(counts[i]) / 2f, iconY);
                }
                dkNumber(c, tickedCount("tick" + move, counts[i]), countLeft, iconY + text.getTextSize() * 0.36f, false);
                c.restoreToCount(countSaved);
            }
            drawActionIcon(c, r, actionIcon(move));
            c.restoreToCount(saved);
        }
    }

    // Counts going up tick up a step at a time, like the game's own counters (about 25 steps a
    // second, quicker for big jumps); going down they change at once.
    private final java.util.HashMap<String, float[]> ticks = new java.util.HashMap<>();

    private String tickedCount(String key, String count) {
        int actual = parseCount(count);
        if (actual < 0) {
            ticks.remove(key);
            return count;
        }
        long now = android.os.SystemClock.uptimeMillis();
        float[] t = ticks.get(key);   // { shown, last time }
        if (t == null || actual < t[0]) {
            ticks.put(key, new float[] { actual, now });
            return count;
        }
        if (t[0] < actual) {
            float dt = Math.min(100f, now - t[1]);
            float rate = Math.max(25f, (actual - t[0]) * 4f) / 1000f;   // steps per ms
            t[0] = Math.min(actual, t[0] + dt * rate);
            animating = true;
        }
        t[1] = now;
        return String.valueOf((int) Math.floor(t[0]));
    }

    private static int parseCount(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // Two-colour vertical/horizontal gradients, kept and reused (the boards don't move, so the
    // same ones come back every redraw) rather than made afresh each time (less garbage to collect).
    private final android.util.LongSparseArray<LinearGradient> gradients = new android.util.LongSparseArray<>();

    private static long mix(long h, int v) {
        return (h ^ (v & 0xFFFFFFFFL)) * 1099511628211L;
    }

    private LinearGradient lg(float x0, float y0, float x1, float y1, int c0, int c1) {
        long key = 1469598103934665603L;
        key = mix(key, Float.floatToIntBits(x0));
        key = mix(key, Float.floatToIntBits(y0));
        key = mix(key, Float.floatToIntBits(x1));
        key = mix(key, Float.floatToIntBits(y1));
        key = mix(key, c0);
        key = mix(key, c1);
        LinearGradient g = gradients.get(key);
        if (g == null) {
            if (gradients.size() > 400) {
                gradients.clear();   // (layout changed, or something sliding: start over)
            }
            g = new LinearGradient(x0, y0, x1, y1, c0, c1, Shader.TileMode.CLAMP);
            gradients.put(key, g);
        }
        return g;
    }

    /** Largest text size up to {@code max} at which {@code s} fits in {@code width}. */
    /** Width of {@code s} at the current text size, in whichever font outlined() will use. */
    private float textWidth(String s) {
        return USE_GAME_FONT && GameFont.ready() ? GameFont.measure(s, text.getTextSize(), text) : text.measureText(s);
    }

    private float fitText(String s, float width, float max) {
        text.setTextSize(max);
        float measured = textWidth(s);
        return measured <= width ? max : max * width / measured;
    }

    // ------------------------------------------------------------------------------
    // Touch
    // ------------------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!active || !state.inGame()) {
            return false;
        }
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_POINTER_DOWN) {
            return true;
        }
        int index = event.getActionIndex();
        float x = event.getX(index), y = event.getY(index);
        if (state.paused) {
            if (pausePrevRect.contains(x, y)) {
                stepPauseLevel(-1);
            } else if (pauseNextRect.contains(x, y)) {
                stepPauseLevel(1);
            }
            return true;
        }

        if (state.cutscene) {
            return true;   // nothing to tap during a cutscene
        }

        float ox = x - osX, oy = y - osY, dynR = osR;
        if (buttonsMode == GameState.BUTTONS_ON_Z && slideIn[0] > 0.6f) {
            ox = x - zDynX;   // the dynamic button, slid in at the top of the column
            oy = y - zDynY;
            dynR = zDynR;
        } else if (!buttonsShown) {
            ox = oy = Float.MAX_VALUE / 4;   // no touch buttons: only the Kong barrels
        }
        if (moves.showCancel() && ox * ox + oy * oy <= dynR * dynR * 1.3f) {
            moves.cancelAbility(this);
            return true;
        }
        if (moves.showOrangstand() && ox * ox + oy * oy <= dynR * dynR * 1.3f) {
            moves.toggleOrangstand(this);
            return true;
        }
        if (moves.zbMoveName() != null && ox * ox + oy * oy <= dynR * dynR * 1.3f) {
            moves.performZbMove(this);
            return true;
        }
        float dx = x - fpX, dy = y - fpY;
        if (fpShown && dx * dx + dy * dy <= fpR * fpR * 1.3f) {
            if (moves.available(TouchMoves.Move.FIRST_PERSON)) {
                doMove(TouchMoves.Move.FIRST_PERSON);
            }
            return true;
        }
        for (int i = 0; i < 4; i++) {
            if (actionRects[i].contains(x, y) && (buttonsShown || slideIn[i + 1] > 0.6f)) {
                if (owned(ACTIONS[i]) && moves.available(ACTIONS[i]) && moves.running == null) {
                    doMove(ACTIONS[i]);
                } else if (owned(ACTIONS[i]) && state.inGame() && !moves.greyed(ACTIONS[i])
                        && (GameState.gameFeel() & GameState.FEEL_MOVEMENT_POLISH) != 0) {
                    bufferMove(ACTIONS[i]);   // pressed mid-move: happens as soon as it can
                }
                return true;
            }
        }

        for (int i = 0; i < tabRects.length; i++) {
            if (tabRects[i].contains(x, y)) {
                if (isLocked(i)) {
                    return true;
                }
                boolean current = state.inGame() && i == state.currentKong;
                if (i < state.kongCount() && trySwap(i, current)) {
                    return true;
                }
                // Tapping the Kong you're playing (or the one already shown) goes back to
                // following whoever you play as.
                selectedKong = (current || i == selectedKong) ? -1 : i;
                removeCallbacks(lookTimeout);
                if (selectedKong != -1) {
                    postDelayed(lookTimeout, LOOK_TIMEOUT_MS);
                }
                Haptics.tap(this);
                invalidate();
                return true;
            }
        }
        return true;
    }
}
