package io.github.askt_clot.hyperalive.hook;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Places the native AOD notification rows below the module content without changing their X coordinates. */
final class AodNotificationPlacement {
    private static final float GAP_DP = 8f;

    private final RowOffset focusOffset = new RowOffset();
    private final RowOffset iconOffset = new RowOffset();
    private final WeakHashMap<ViewGroup, ClipState> clipping = new WeakHashMap<>();
    private final Set<ViewGroup> rowAncestors = new HashSet<>();
    private final Matrix transform = new Matrix();
    private final RectF rowBounds = new RectF();
    private final RectF childBounds = new RectF();
    private final float[] verticalAxis = new float[2];
    private long iconSlideStartedAt = -1L;
    private float oldFocusSpace;
    private float targetFocusSpace;
    private boolean anchorKnown;

    void place(View root, List<WeakReference<View>> focusRows, List<WeakReference<View>> iconRows,
               float anchorBottom) {
        Display display = root.getDisplay();
        if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY) {
            restore();
            return;
        }

        float focusBottom = placeFirst(root, focusRows, focusOffset, anchorBottom, true);
        float focusSpace = focusBottom - anchorBottom;
        long now = SystemClock.uptimeMillis();
        if (!anchorKnown || iconOffset.view() == null) {
            targetFocusSpace = focusSpace;
            iconSlideStartedAt = -1L;
            anchorKnown = true;
        } else if ((targetFocusSpace > 0f) != (focusSpace > 0f)) {
            oldFocusSpace = currentFocusSpace(now);
            targetFocusSpace = focusSpace;
            iconSlideStartedAt = now;
        } else {
            targetFocusSpace = focusSpace;
        }
        placeFirst(root, iconRows, iconOffset, anchorBottom + currentFocusSpace(now), false);
        if (iconSlideStartedAt >= 0L && now - iconSlideStartedAt < AodEntranceMotion.ICON_SLIDE_MS) {
            root.postInvalidateOnAnimation();
        }
        updateClipping(root);
    }

    private float currentFocusSpace(long now) {
        if (iconSlideStartedAt < 0L) return targetFocusSpace;
        float progress = AodEntranceMotion.iconProgress(now - iconSlideStartedAt);
        return oldFocusSpace + (targetFocusSpace - oldFocusSpace) * progress;
    }

    private float placeFirst(View root, List<WeakReference<View>> rows, RowOffset offset,
                             float anchorBottom, boolean focus) {
        for (WeakReference<View> reference : rows) {
            View row = reference.get();
            // Lay out the rows during the native fade's transparent start. A render-thread
            // alpha animation can keep View.getAlpha() at zero until its last frame.
            if (!layoutReady(row) || row.getRootView() != root || !(row.getParent() instanceof ViewGroup)) continue;

            rowBounds.setEmpty();
            collectBounds(root, row, focus);
            if (rowBounds.isEmpty()) continue;

            float top = anchorBottom + GAP_DP * root.getResources().getDisplayMetrics().density;
            float scale = focus ? Math.max(0.1f, row.getScaleY()) : 1f;
            // Reserve the capsule's full height even while its native 0.8x scale is animating.
            float bottom = top + rowBounds.height() / scale;
            if (bottom > root.getHeight()) continue;
            if (alignTop(root, row, offset, top)) return bottom;
        }
        offset.restore();
        return anchorBottom;
    }

    private boolean alignTop(View root, View row, RowOffset offset, float top) {
        if (!(row.getParent() instanceof ViewGroup)) return false;
        transform.reset();
        ((ViewGroup) row.getParent()).transformMatrixToGlobal(transform);
        root.transformMatrixToLocal(transform);
        verticalAxis[0] = 0f;
        verticalAxis[1] = 1f;
        transform.mapVectors(verticalAxis);
        // Moving along the parent Y axis must not change the row's screen X.
        if (Math.abs(verticalAxis[1]) < 0.01f || Math.abs(verticalAxis[0]) > 0.001f) return false;
        float deltaY = (top - rowBounds.top) / verticalAxis[1];
        if (!Float.isFinite(deltaY)) return false;
        offset.apply(row, deltaY, top);
        return true;
    }

    private void collectBounds(View root, View row, boolean focus) {
        if (focus && row instanceof ViewGroup) {
            // Use complete focus-card bounds, including their background and padding.
            ViewGroup container = (ViewGroup) row;
            for (int i = 0; i < container.getChildCount(); i++) {
                View card = container.getChildAt(i);
                if (layoutReady(card)) includeBounds(root, card);
            }
        } else {
            collectIcons(root, row);
        }
    }

    private void collectIcons(View root, View node) {
        if (node.getVisibility() != View.VISIBLE) return;
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) collectIcons(root, group.getChildAt(i));
        } else if (!(node instanceof ImageView) || ((ImageView) node).getDrawable() != null) {
            includeBounds(root, node);
        }
    }

    private void includeBounds(View root, View node) {
        if (node.getWidth() <= 0 || node.getHeight() <= 0) return;
        transform.reset();
        node.transformMatrixToGlobal(transform);
        root.transformMatrixToLocal(transform);
        childBounds.set(0f, 0f, node.getWidth(), node.getHeight());
        transform.mapRect(childBounds);
        rowBounds.union(childBounds);
    }

    void holdUntilHidden(View root) {
        iconSlideStartedAt = -1L;
        anchorKnown = false;
        holdRow(root, focusOffset, true);
        holdRow(root, iconOffset, false);
        updateClipping(root);
    }

    private void holdRow(View root, RowOffset offset, boolean focus) {
        View row = offset.view();
        // Native alpha can already read zero while the render thread is still drawing
        // the outgoing row. Keep the last drawn Y until SystemUI hides or detaches it.
        if (!layoutReady(row) || row.getRootView() != root) {
            offset.restore();
            return;
        }
        rowBounds.setEmpty();
        collectBounds(root, row, focus);
        if (!rowBounds.isEmpty()) alignTop(root, row, offset, offset.top);
    }

    void restore() {
        focusOffset.restore();
        iconOffset.restore();
        iconSlideStartedAt = -1L;
        anchorKnown = false;
        for (Map.Entry<ViewGroup, ClipState> entry : clipping.entrySet()) {
            entry.getValue().restore(entry.getKey());
        }
        clipping.clear();
    }

    private void updateClipping(View root) {
        // A focus card and app icons can share ancestors. Keep clipping disabled until both leave.
        addAncestors(root, focusOffset.view());
        addAncestors(root, iconOffset.view());
        Iterator<Map.Entry<ViewGroup, ClipState>> entries = clipping.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<ViewGroup, ClipState> entry = entries.next();
            ViewGroup group = entry.getKey();
            if (!rowAncestors.contains(group)) {
                entry.getValue().restore(group);
                entries.remove();
            }
        }
        for (ViewGroup group : rowAncestors) {
            ClipState state = clipping.get(group);
            if (state == null) {
                state = new ClipState(group);
                clipping.put(group, state);
            }
            state.relax(group);
        }
        rowAncestors.clear();
    }

    private void addAncestors(View root, View row) {
        if (row == null) return;
        for (ViewParent parent = row.getParent(); parent instanceof ViewGroup && parent != root;
                parent = parent.getParent()) {
            rowAncestors.add((ViewGroup) parent);
        }
    }

    private static boolean layoutReady(View view) {
        return view != null && view.isAttachedToWindow() && view.isShown();
    }

    private static final class RowOffset {
        private WeakReference<View> row;
        private float baseY;
        private float appliedY;
        private float top;

        View view() {
            return row == null ? null : row.get();
        }

        void apply(View view, float deltaY, float top) {
            float currentY = view.getTranslationY();
            if (view != view()) {
                restore();
                row = new WeakReference<>(view);
                baseY = appliedY = currentY;
            } else if (currentY != appliedY) {
                baseY = currentY;
            }
            this.top = top;
            appliedY = Math.abs(deltaY) <= 0.25f ? currentY : currentY + deltaY;
            if (appliedY != currentY) view.setTranslationY(appliedY);
        }

        void restore() {
            View view = view();
            if (view != null && view.getTranslationY() == appliedY) view.setTranslationY(baseY);
            row = null;
        }
    }

    private static final class ClipState {
        private final boolean children;
        private final boolean padding;
        private final boolean containerOverlap;

        ClipState(ViewGroup view) {
            children = view.getClipChildren();
            padding = view.getClipToPadding();
            containerOverlap = "clock_container".equals(StateCoordinator.idNameOf(view))
                    && view.getHasOverlappingRendering();
        }

        void relax(ViewGroup view) {
            if (view.getClipChildren()) view.setClipChildren(false);
            if (view.getClipToPadding()) view.setClipToPadding(false);
            // The native desktop fade would otherwise composite this container into a
            // layer bounded by its layout, clipping the rows moved below the widgets.
            if (containerOverlap && view.getHasOverlappingRendering()) {
                view.forceHasOverlappingRendering(false);
                view.invalidate();
            }
        }

        void restore(ViewGroup view) {
            if (!view.getClipChildren()) view.setClipChildren(children);
            if (!view.getClipToPadding()) view.setClipToPadding(padding);
            if (containerOverlap && !view.getHasOverlappingRendering()) {
                view.forceHasOverlappingRendering(true);
                view.invalidate();
            }
        }
    }
}
