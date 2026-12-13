package app.revanced.extension.synccompat;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.Spanned;
import android.widget.TextView;
import java.lang.ref.WeakReference;

/** Draw in the existing image box. The adjacent CustomUrlSpan still owns the exact tap URL. */
public final class InlineMediaFallback {
    private InlineMediaFallback() {}

    interface Renderer {
        CharSequence text(Object view);
        Drawable label(Object view, int width, int height);
    }
    static Renderer renderer = new AndroidRenderer();

    // Glide may synchronously deliver a cached replacement while the target binding is cleared.
    static final ThreadLocal<Object> replacing = new ThreadLocal<>();

    public static boolean current(Object span, WeakReference<?> binding) {
        if (replacing.get() == span) return true;
        Object owner = binding == null ? null : binding.get();
        if (owner == null) return false;
        try {
            CharSequence text = renderer.text(owner);
            return text instanceof Spanned && ((Spanned) text).getSpanStart(span) >= 0;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    public static Drawable failed(Object span, WeakReference<?> binding, int width, int height) {
        Object owner = binding == null ? null : binding.get();
        if (owner == null || width <= 0 || height <= 0) return null;
        try {
            if (!linked(renderer.text(owner), span)) return null;
            float scale = Math.min(1f, 320f / Math.max(width, height));
            return renderer.label(owner, Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)));
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static boolean linked(CharSequence text, Object span) {
        if (!(text instanceof Spanned)) return false;
        Spanned body = (Spanned) text;
        int start = body.getSpanStart(span), end = body.getSpanEnd(span);
        if (start < 0 || end <= start) return false;
        for (Object candidate : body.getSpans(start, end, Object.class)) {
            if (!"mb.d".equals(candidate.getClass().getName()) ||
                    body.getSpanStart(candidate) > start || body.getSpanEnd(candidate) < end) continue;
            return true;
        }
        return false;
    }

    private static final class AndroidRenderer implements Renderer {
        @Override public CharSequence text(Object view) { return ((TextView) view).getText(); }

        @Override public Drawable label(Object owner, int width, int height) {
            TextView view = (TextView) owner;
            Bitmap tile = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
            Canvas canvas = new Canvas(tile);
            canvas.drawColor(0xff233448);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(0xffeef6ff);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(Math.min(20f, Math.min(width / 7f, height / 2f)));
            paint.setUnderlineText(true);
            canvas.drawText("Open media", width / 2f, (height - paint.ascent() - paint.descent()) / 2f, paint);
            return new BitmapDrawable(view.getResources(), tile);
        }
    }
}
