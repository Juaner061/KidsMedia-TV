package org.kidsmediatv.app;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.view.Gravity;

/** Static colour field, bilinearly sampled by Android. No per-frame work. */
final class PastelSky {
    static BitmapDrawable create(Resources resources) {
        int[] colors = {
            0xfff4f8f8,0xffffece1,0xffdbf8ff,0xfffff9cb,0xfffff2cc,
            0xffdaf3ff,0xffffe8de,0xffd9f2ff,0xfffff5d5,0xfffff9cb,
            0xfffff2dd,0xffe2f7ed,0xfffff5ed,0xffffe5f1,0xfffff6cb,
            0xffdff4ff,0xffecebff,0xffffeddc,0xfff5e0ff,0xffdcf6f4
        };
        Bitmap bitmap = Bitmap.createBitmap(colors, 5, 4, Bitmap.Config.ARGB_8888);
        BitmapDrawable result = new BitmapDrawable(resources, bitmap);
        result.setGravity(Gravity.FILL);
        result.setFilterBitmap(true);
        result.setDither(true);
        return result;
    }
}
