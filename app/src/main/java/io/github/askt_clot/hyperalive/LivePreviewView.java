package io.github.askt_clot.hyperalive;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.function.IntSupplier;

/**
 * 首页/编辑器的**动态效果图**：里面有 TextureView（实时渲染）+ ImageView（静态回退），
 * 照 OpenAlive 的 HomeScenePreview 做法 —— 有渲染管线就实时跑，没有就显示静态效果图。
 *
 * <p>实时画面由 {@link LensRenderer} 画到 TextureView 自己的 Surface 上，
 * 用视图尺寸当渲染分辨率（比全屏小很多，开销低），与壁纸引擎共用同一套 shader 与参数。
 */
final class LivePreviewView extends FrameLayout implements TextureView.SurfaceTextureListener {

    private final TextureView texture;
    private final ImageView still;
    private final boolean wallpaperWidgetBlur;
    private final Runnable showStillRunnable = this::showStillIfNoFrame;
    private LensRenderer renderer;
    private Surface surface;
    private PreviewStatusBar previewStatusBar;
    private int mode;
    private boolean active;

    LivePreviewView(Context c, int mode) {
        this(c, mode, false);
    }

    LivePreviewView(Context c, int mode, boolean wallpaperWidgetBlur) {
        super(c);
        this.mode = mode;
        this.wallpaperWidgetBlur = wallpaperWidgetBlur;
        setBackgroundColor(Color.BLACK);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, getWidth(), getHeight(),
                        12 * getResources().getDisplayMetrics().density);
            }
        });
        setClickable(false);
        setFocusable(false);
        texture = new TextureView(c);
        texture.setSurfaceTextureListener(this);
        texture.setClickable(false);
        addView(texture, new LayoutParams(-1, -1));
        still = new ImageView(c);
        still.setScaleType(ImageView.ScaleType.CENTER_CROP);
        still.setVisibility(GONE);
        addView(still, new LayoutParams(-1, -1));

        this.aodStyle = AodStyleSettings.getStyle(c);
        this.aodPosition = AodStyleSettings.getPositions(c)[aodStyle];
        ensureAodClock();
    }

    void setPreviewStatusBar(PreviewStatusBar previewStatusBar) {
        this.previewStatusBar = previewStatusBar;
        if (previewStatusBar != null) {
            still.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (active && still.getVisibility() == VISIBLE) previewStatusBar.sampleStill(still);
            });
        }
    }

    private FlymeClockView aodClock;
    private SceneWidgetView widgets;
    private TextView widgetEditor;
    private IntSupplier widgetEditorUnits;
    private ClockSettings.Config widgetDraft;
    private int aodStyle = AodStyleSettings.STYLE_SET_SAIL;
    private int aodPosition;
    private boolean aodStyleOverridden = false;
    private boolean aodPositionGuidesVisible;
    private Paint aodPositionGuidePaint;
    private int draftPhotoTextures = -1;

    void setPhotoTextureStyles(int selection) {
        draftPhotoTextures = selection;
        if (renderer != null) renderer.setPhotoTextureStyles(selection);
    }

    void setCommittedAodStyle(int style) {
        aodStyle = style;
        aodPosition = AodStyleSettings.getPositions(getContext())[style];
        aodStyleOverridden = false;
        syncAodStyle();
    }

    void setAodStyle(int style, int position) {
        aodStyle = style;
        aodPosition = position;
        aodStyleOverridden = true;
        syncAodStyle();
        if (aodPositionGuidesVisible) invalidate();
    }

    void setAodPositionGuidesVisible(boolean visible) {
        if (aodPositionGuidesVisible == visible) return;
        aodPositionGuidesVisible = visible;
        invalidate();
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (!aodPositionGuidesVisible) return;
        if (aodPositionGuidePaint == null) {
            float density = getResources().getDisplayMetrics().density;
            aodPositionGuidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            aodPositionGuidePaint.setColor(0xC0FFFFFF);
            aodPositionGuidePaint.setStrokeWidth(density * 0.75f);
            aodPositionGuidePaint.setPathEffect(new DashPathEffect(
                    new float[]{6f * density, 4f * density}, 0f));
        }
        float x = getWidth() * (0.5f + AodStyleSettings.positionX(aodPosition));
        float y = getHeight() * (0.5f - Motion.AOD_Y - AodStyleSettings.positionY(aodPosition));
        canvas.drawLine(x, 0f, x, getHeight(), aodPositionGuidePaint);
        canvas.drawLine(0f, y, getWidth(), y, aodPositionGuidePaint);
    }

    private void syncAodStyle() {
        if (renderer != null) {
            renderer.setAodStyle(aodStyle);
            renderer.setAodPosition(aodPosition);
        }
        if (aodClock != null) {
            aodClock.setAodVisualStyle(aodStyle);
        }
    }

    void refreshAodClock() {
        if (aodClock != null && (mode == Motion.AOD || mode == Motion.LOCK)) {
            aodClock.reloadConfig();
        }
    }

    void applyAodClockConfig(ClockSettings.Config c) {
        widgetDraft = c == null ? null : c.copy();
        showWidgets(c);
        if (aodClock != null) {
            if (c != null && !c.enabled) {
                aodClock.setVisibility(GONE);
            } else {
                aodClock.setVisibility(VISIBLE);
                aodClock.applyConfig(c);
            }
        }
    }

    private void ensureAodClock() {
        if (mode != Motion.AOD && mode != Motion.LOCK) {
            if (aodClock != null) {
                aodClock.setClockMode(mode, true);
            }
            showWidgets(null);
            return;
        }
        if (aodClock == null) {
            aodClock = new FlymeClockView(getContext(), true);
            aodClock.setAodVisualStyle(aodStyle);
            aodClock.setClickable(false);
            aodClock.setFocusable(false);
            int[] real = FlymeClockView.realScreenSize(getContext());
            addView(aodClock, new LayoutParams(real[0], real[1]));
        }
        aodClock.setClockMode(mode, false);
        ClockSettings.Config cur = widgetDraft != null ? widgetDraft : ClockSettings.getDirect(getContext(), mode);
        showWidgets(cur);
        aodClock.applyConfig(cur);
        post(this::scaleAodClock);
    }

    private void showWidgets(ClockSettings.Config config) {
        boolean editingWidgets = widgetEditor != null && (mode == Motion.AOD || mode == Motion.LOCK);
        if (widgets == null && (editingWidgets || (config != null && config.widgets != 0))) {
            widgets = new SceneWidgetView(getContext(), true);
            if (wallpaperWidgetBlur) widgets.enablePreviewBackdrop(this::updateWidgetBackdrop);
            addView(widgets, new LayoutParams(-1, -1));
        }
        if (widgets != null) {
            widgets.show(mode == Motion.AOD, config == null ? 0 : config.widgets,
                    config != null && config.enabled, config == null ? 0 : config.offsetY);
            updateWidgetBackdrop();
        }
        if (widgetEditor != null) {
            widgetEditor.setVisibility(editingWidgets ? VISIBLE : GONE);
            if (editingWidgets) {
                boolean empty = config == null || SceneWidgets.normalize(config.widgets) == 0;
                widgetEditor.setText(empty ? getContext().getText(R.string.scene_widget_add) : null);
                widgetEditor.setContentDescription(getContext().getText(
                        empty ? R.string.scene_widget_add_description : R.string.scene_widget_manage));
                requestLayout();
            }
        }
    }

    void setWidgetEditorAction(OnClickListener action, IntSupplier occupiedUnits) {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable frame = new GradientDrawable();
        frame.setCornerRadius(16f * density);
        frame.setColor(0x160E141B);
        frame.setStroke(Math.max(1, Math.round(1.5f * density)), new ColorStateList(
                new int[][]{{android.R.attr.state_pressed}, {android.R.attr.state_focused}, {}},
                new int[]{0xA6FFFFFF, 0xA6FFFFFF, 0x4DFFFFFF}));

        widgetEditor = new TextView(getContext());
        widgetEditor.setGravity(Gravity.CENTER);
        widgetEditor.setTextSize(15);
        widgetEditor.setTextColor(0xFFF8FAFD);
        widgetEditor.setShadowLayer(2f * density, 0, density, 0x99000000);
        widgetEditor.setBackground(frame);
        widgetEditor.setFocusable(true);
        widgetEditor.setOnClickListener(action);
        widgetEditor.setVisibility(GONE);
        widgetEditorUnits = occupiedUnits;
        LayoutParams layout = new LayoutParams(0, 0, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        addView(widgetEditor, widgets == null ? getChildCount() : indexOfChild(widgets), layout);
        ensureAodClock();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        if (widgetEditor != null && widgetEditor.getVisibility() != GONE && widgets != null) {
            int width = MeasureSpec.getSize(widthSpec);
            int height = MeasureSpec.getSize(heightSpec);
            float density = getResources().getDisplayMetrics().density;
            // Flyme scales its whole editor preview into the space left by the 74dp and 141dp margins.
            float flymeScale = height > 215f * density ? 1f - 215f * density / height : 1f;
            // Both scenes use the lock preview frame, inset by 9dp per side before scaling.
            float rowWidth = widgets.rowWidth(width, widgetEditorUnits.getAsInt());
            float lockFrameWidth = (width - 18f * density) * flymeScale;
            float frameWidth = Math.max(lockFrameWidth, rowWidth + 8f * density);
            float frameHeight = (SceneWidgetArtwork.HEIGHT + 8f) * density;
            LayoutParams layout = (LayoutParams) widgetEditor.getLayoutParams();
            layout.width = Math.min(width, Math.round(frameWidth));
            layout.height = Math.min(height, Math.round(frameHeight));
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    private void positionWidgetEditor() {
        if (widgetEditor == null || widgetEditor.getVisibility() != VISIBLE
                || widgets == null || getWidth() == 0 || getHeight() == 0) return;
        float center = widgets.rowCenterY(getWidth(), getHeight());
        widgetEditor.setTranslationY(center - widgetEditor.getLayoutParams().height / 2f);
    }

    private void updateWidgetBackdrop() {
        if (widgets == null) return;
        boolean lock = active && mode == Motion.LOCK;
        ImageView fallback = lock && still.getVisibility() == VISIBLE ? still : null;
        widgets.capturePreviewStill(fallback);
        if (renderer != null) {
            renderer.setPreviewWidgetLayout(lock && fallback == null ? widgets.previewBackdropLayout() : null);
        }
    }

    void refreshWidgets() {
        if (widgets != null) widgets.refreshNow();
    }

    private void scaleAodClock() {
        if (aodClock == null || getWidth() <= 0 || getHeight() <= 0) return;
        int[] real = FlymeClockView.realScreenSize(getContext());
        int screenW = real[0];
        int screenH = real[1];

        float scaleX = (float) getWidth() / (float) screenW;
        float scaleY = (float) getHeight() / (float) screenH;

        aodClock.setPivotX(0);
        aodClock.setPivotY(0);
        aodClock.setScaleX(scaleX);
        aodClock.setScaleY(scaleY);
        aodClock.setTranslationX(0);
        aodClock.setTranslationY(0);
    }

    private String photoName;
    /** 桌面来源（编辑器传入的当前选择）；-1 = 用模块记录里的值（首页瓦片）。 */
    private int homeKind = -1;
    /** 编辑器当前选中的内置动态壁纸标识；null = 首页瓦片按 LastSet 读取。 */
    private String dynamicComponent;
    /** 编辑器草稿会话 ID；null = 首页等非草稿场景，仅读取已提交照片。 */
    private String draftSessionId;

    /** 编辑器用：绑定当前编辑会话的草稿 ID（null 表示仅读正式已提交照片）。 */
    void setDraftSessionId(String sessionId) {
        draftSessionId = sessionId;
    }

    /** 编辑器用：告诉预览"桌面现在是什么来源"，切档时据此换照片。 */
    void setHomeKind(int kind) {
        homeKind = kind;
    }

    /** 编辑器用：告诉预览当前选中的动态壁纸组件（从壁纸库点进来时非空）。 */
    void setDynamicComponent(String comp) {
        dynamicComponent = comp;
    }

    /** 当前动态壁纸标识，否则返回 null。 */
    private String activeDynamicComponent() {
        int kind = homeKind >= 0 ? homeKind : LastSet.kind(getContext());
        if (kind == LastSet.KIND_DYNAMIC) {
            if (dynamicComponent != null && !dynamicComponent.isEmpty()) {
                return dynamicComponent;
            }
            String saved = LastSet.component(getContext());
            if (saved != null && !saved.isEmpty()) {
                return saved;
            }
        }
        return null;
    }

    /** 预览该读哪张照片：动态壁纸模式走自带预览图；自绘模式熄屏/锁屏=锁屏照片，桌面按来源。 */
    private String photoForScene() {
        if (activeDynamicComponent() != null) {
            return null;
        }
        if (mode == Motion.LOCK || mode == Motion.AOD) {
            return PhotoDraftStore.effectiveSource(getContext(), draftSessionId, PhotoStore.LOCK);
        }
        int kind = homeKind >= 0 ? homeKind : LastSet.kind(getContext());
        if (kind == LastSet.KIND_PHOTO) {
            return PhotoDraftStore.effectiveSource(getContext(), draftSessionId, PhotoStore.HOME);
        }
        if (kind == LastSet.KIND_FOLLOW) {
            return PhotoDraftStore.effectiveSource(getContext(), draftSessionId, PhotoStore.LOCK);
        }
        return null;                    // 桌面是魅族 Alive 动态壁纸 → 走静态效果图
    }

    /** 选完照片调用：立刻换成新照片（不用再选第二次）。 */
    void reloadPhoto() {
        if (widgets != null) widgets.clearPreviewBackdrop();
        if (previewStatusBar != null) previewStatusBar.previewChanged();
        photoName = photoForScene();
        if (renderer != null) {
            syncPreviewPhotos();
            renderer.requestPhotoReloadForce();
        }
    }

    /** 当前动态壁纸对应的 OpenAlive 实时渲染器 variant ID（0=无/非动态壁纸）。 */
    private int activeDynamicVariant() {
        String comp = activeDynamicComponent();
        DynamicWallpapers.Entry entry = DynamicWallpapers.find(comp);
        return entry == null ? 0 : entry.variant;
    }

    /** 将锁屏图、独立桌面图、留光相框图以及动态壁纸 variant 同步给预览渲染器（编辑器中优先读草稿）。 */
    private void syncPreviewPhotos() {
        if (renderer == null) {
            return;
        }
        renderer.setPhotoTextureStyles(draftPhotoTextures >= 0 ? draftPhotoTextures
                : PhotoTextureSettings.get(getContext()));
        int variant = activeDynamicVariant();
        renderer.setDynamicVariant(variant);
        if (variant > 0) {
            return;
        }
        Context ctx = getContext();
        int kind = homeKind >= 0 ? homeKind : LastSet.kind(ctx);
        String lockSource = PhotoDraftStore.effectiveSource(ctx, draftSessionId, PhotoStore.LOCK);
        String homeSource = (kind == LastSet.KIND_PHOTO
                && PhotoDraftStore.hasEffective(ctx, draftSessionId, PhotoStore.HOME))
                ? PhotoDraftStore.effectiveSource(ctx, draftSessionId, PhotoStore.HOME)
                : null;
        String frameSource = PhotoDraftStore.effectiveSource(ctx, draftSessionId, PhotoStore.FRAME);
        renderer.setPreviewPhotos(lockSource, homeSource, frameSource);
    }

    /** 渲染还没出帧时先显示的效果图（assets 里的兜底）。 */
    void setFallbackAsset(String asset) {
        try (java.io.InputStream in = getContext().getAssets().open(asset)) {
            still.setImageBitmap(android.graphics.BitmapFactory.decodeStream(in));
        } catch (Throwable t) {
            android.util.Log.w(Root.TAG, "效果图缺失 " + asset, t);
        }
    }

    /** 换场景（编辑器切三态用）。 */
    void setScene(int scene) {
        setScene(scene, true);
    }

    /** animate=true 时播放官方过渡（熄屏→锁屏是 950ms 圆扩散 EXPAND，→桌面是 tr2）。 */
    void setScene(int scene, boolean animate) {
        if (mode != scene) {
            widgetDraft = null;
            if (widgets != null) widgets.clearPreviewBackdrop();
        }
        mode = scene;
        ensureAodClock();
        if (aodClock != null) {
            aodClock.setClockMode(scene, animate);
        }
        photoName = photoForScene();
        if (renderer != null) {
            syncPreviewPhotos();
            renderer.setMode(scene, animate);
        }
        // 场景变了可能要从静态图切回实时（桌面动态壁纸 ↔ 自绘）
        if (active) {
            startScene();
        }
    }

    /** 进页面：能实时就实时，否则显示静态效果图。 */
    void startScene() {
        active = true;
        if (previewStatusBar != null) previewStatusBar.previewChanged();
        if (!aodStyleOverridden) {
            aodStyle = AodStyleSettings.getStyle(getContext());
            aodPosition = AodStyleSettings.getPositions(getContext())[aodStyle];
        }
        ensureAodClock();
        syncAodStyle();
        String fresh = photoForScene();
        photoName = fresh;
        if (renderer != null) {
            syncPreviewPhotos();
        }
        Bitmap fallback = staticFallback();
        if (fallback != null) {
            releaseSurface();
            texture.setVisibility(GONE);
            still.setImageBitmap(fallback);
            still.setVisibility(VISIBLE);
            if (previewStatusBar != null) previewStatusBar.sampleStill(still);
            updateWidgetBackdrop();
            return;
        }
        texture.setVisibility(VISIBLE);
        still.setVisibility(GONE);      // 占位图不再盖住效果图
        if (texture.isAvailable()) {
            attach(texture.getSurfaceTexture());
        }
        updateWidgetBackdrop();
        // 只有"渲染真的没起来"才把占位图顶出来（避免一片黑）
        removeCallbacks(showStillRunnable);
        postDelayed(showStillRunnable, 1200);
    }

    /** 离开页面：销毁 GL 线程（不留后台渲染）。 */
    void stopScene() {
        active = false;
        removeCallbacks(showStillRunnable);
        releaseSurface();
    }

    /** 这个场景有没有"我们自己的管线"；若魅族动态壁纸已有 OpenAlive 实时管线则直接实时渲染，否则退回静态效果图。 */
    private Bitmap staticFallback() {
        String comp = activeDynamicComponent();
        if (comp != null) {
            android.graphics.drawable.Drawable d =
                    DynamicWallpapers.thumbnailFor(getContext(), comp);
            Bitmap bmp = LivePreview.toBitmap(d);
            if (bmp != null) {
                still.setImageBitmap(bmp);
            }
            if (activeDynamicVariant() > 0) {
                return null; // 有实时 OpenGL 动态预览管线，不退回静态图
            }
            return bmp;
        }
        return null;
    }

    private void attach(SurfaceTexture st) {
        if (!active || renderer != null || st == null) {
            return;
        }
        surface = new Surface(st);
        renderer = new LensRenderer(getContext(), surface);
        syncAodStyle();
        photoName = photoForScene();
        syncPreviewPhotos();
        // 首次落位一律用静稳态：熄屏靠 speed=1 持续自转，但不重播入场动画
        //（否则每次进页面都"嗖"一下，看起来比编辑器里转得快）。用户切场景才播过渡。
        renderer.setMode(mode, false);
        renderer.setVisible(true);
        updateWidgetBackdrop();
        renderer.start();
        android.util.Log.i(Root.TAG, "预览已启动 mode=" + mode + " " + texture.getWidth()
                + "x" + texture.getHeight());
    }

    private void showStillIfNoFrame() {
        if (!active || still.getDrawable() == null) {
            return;
        }
        if (renderer == null || !renderer.hasDrawn()) {
            still.setVisibility(VISIBLE);
            if (previewStatusBar != null) {
                previewStatusBar.previewChanged();
                previewStatusBar.sampleStill(still);
            }
            if (widgets != null) widgets.clearPreviewBackdrop();
            updateWidgetBackdrop();
            android.util.Log.w(Root.TAG, "预览没出帧，退回占位图 mode=" + mode);
        }
    }

    private void releaseSurface() {
        if (previewStatusBar != null) previewStatusBar.previewChanged();
        if (widgets != null) {
            widgets.clearPreviewBackdrop();
            widgets.setCompositedPreviewLayout(null);
        }
        if (renderer != null) {
            renderer.stop();
            renderer = null;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        attach(st);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        releaseSurface();
        attach(st);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        releaseSurface();
        return true;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        scaleAodClock();
        boolean widgetRowMoved = widgets != null
                && widgets.setClockInfoBottom(aodClock == null ? 0f : aodClock.infoBottomIn(widgets));
        positionWidgetEditor();
        if (changed || widgetRowMoved) updateWidgetBackdrop();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        post(this::scaleAodClock);
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
        if (widgets != null) {
            widgets.setCompositedPreviewLayout(renderer == null ? null : renderer.compositedPreviewWidgetLayout());
        }
        if (active && previewStatusBar != null && still.getVisibility() != VISIBLE) {
            previewStatusBar.sampleSurface(surface, texture.getWidth(), texture.getHeight());
        }
    }
}
