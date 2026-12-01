package org.mobileharness.fixture;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** Public deterministic synthetic content, never a captured or replayed application image. */
public final class VisualAbSceneActivity extends Activity {
    private SceneView scene;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setDecorFitsSystemWindows(false);
        String requested = getIntent().getStringExtra("scene");
        String kind = "PHOTO".equals(requested) ? "PHOTO" : "SOLID_WHITE".equals(requested) ? "SOLID_WHITE" : "UI";
        scene = new SceneView(kind);
        setContentView(scene);
        getWindow().getDecorView().post(this::hideBars);
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) hideBars();
    }
    private void hideBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.systemBars());
        }
    }
    @Override protected void onDestroy() {
        if (scene != null) scene.clear();
        super.onDestroy();
    }
    private final class SceneView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean photo;
        private final boolean solidWhite;
        private Bitmap texture;
        SceneView(String kind) {
            super(VisualAbSceneActivity.this);
            photo = "PHOTO".equals(kind);
            solidWhite = "SOLID_WHITE".equals(kind);
            setContentDescription("Synthetic visual A B " + kind);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            setFocusable(true);
            if (photo) {
                final int width = 1080, height = 2280;
                texture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                int[] row = new int[width];
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        int seed = x * 0x45d9f3b + y * 0x119de1f3;
                        seed = (seed ^ (seed >>> 16)) * 0x45d9f3b;
                        int noise = (seed ^ (seed >>> 16)) & 31;
                        int wave = ((x / 19 + y / 27) & 31);
                        int r = 28 + x * 130 / width + noise;
                        int g = 50 + y * 110 / height + wave + noise;
                        int b = 155 - y * 80 / height + x * 35 / width + noise;
                        row[x] = Color.rgb(r, g, b);
                    }
                    texture.setPixels(row, 0, width, 0, y, width, 1);
                }
                java.util.Arrays.fill(row, 0);
                texture.setHasAlpha(false);
            }
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (solidWhite) {
                canvas.drawColor(Color.WHITE);
                return;
            }
            float sx = getWidth() / 1080f, sy = getHeight() / 2280f;
            canvas.save(); canvas.scale(sx, sy);
            if (photo) {
                paint.setFilterBitmap(false);
                canvas.drawBitmap(texture, 0, 0, paint);
                paint.setColor(Color.rgb(248, 249, 252));
                canvas.drawRoundRect(60, 130, 1020, 370, 28, 28, paint);
                paint.setColor(Color.rgb(26, 36, 48)); paint.setTextSize(52);
                canvas.drawText("Synthetic landscape", 100, 224, paint);
                paint.setTextSize(32); canvas.drawText("Fixed public texture / no user content", 100, 292, paint);
            } else {
                canvas.drawColor(Color.rgb(248, 250, 253));
                paint.setColor(Color.WHITE); canvas.drawRoundRect(45, 65, 1035, 375, 30, 30, paint);
                paint.setColor(Color.rgb(18, 29, 42)); paint.setTextSize(62);
                canvas.drawText("A clear day", 95, 170, paint);
                paint.setTextSize(34); canvas.drawText("Synthetic observation / stable frame", 95, 245, paint);
                paint.setColor(Color.rgb(214, 233, 255)); canvas.drawRoundRect(95, 285, 405, 337, 16, 16, paint);
                for (int i = 0; i < 6; i++) {
                    float top = 425 + i * 235;
                    paint.setColor(Color.WHITE); canvas.drawRoundRect(45, top, 1035, top + 200, 24, 24, paint);
                    paint.setColor(Color.rgb(63 + i * 12, 133 + i * 9, 210 - i * 8));
                    canvas.drawCircle(125, top + 85, 39, paint);
                    paint.setColor(Color.rgb(29, 39, 52)); paint.setTextSize(39);
                    canvas.drawText("Sample item " + (i + 1), 205, top + 80, paint);
                    paint.setColor(Color.rgb(117, 129, 144)); paint.setTextSize(29);
                    canvas.drawText("A fixed line of public test content", 205, top + 132, paint);
                }
                paint.setColor(Color.rgb(63, 140, 226));
                canvas.drawRoundRect(90, 1980, 990, 2110, 28, 28, paint);
                paint.setColor(Color.WHITE); paint.setTextSize(40);
                canvas.drawText("Continue", 440, 2062, paint);
            }
            canvas.restore();
        }
        void clear() { if (texture != null) { texture.recycle(); texture = null; } }
    }
}
