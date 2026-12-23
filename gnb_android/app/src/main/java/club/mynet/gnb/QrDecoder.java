package club.mynet.gnb;

import com.google.zxing.*;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import java.util.Collections;
import java.util.EnumMap;

final class QrDecoder {
    private final MultiFormatReader reader = new MultiFormatReader();

    QrDecoder() {
        EnumMap<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, true);
        hints.put(DecodeHintType.ALSO_INVERTED, true);
        reader.setHints(hints);
    }

    private String read(Binarizer binarizer) {
        try {
            return reader.decodeWithState(new BinaryBitmap(binarizer)).getText();
        } catch (NotFoundException ignored) {
            return null;
        } finally {
            reader.reset();
        }
    }

    String decode(LuminanceSource source) {
        String result = read(new HybridBinarizer(source));
        return result != null ? result : read(new GlobalHistogramBinarizer(source));
    }

    String frame(byte[] y, int width, int height) {
        int side = Math.min(width, height) * 3 / 4;
        PlanarYUVLuminanceSource full =
            new PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false);
        String result = decode(full.crop((width - side) / 2, (height - side) / 2, side, side));
        return result != null ? result : read(new HybridBinarizer(full));
    }
}
