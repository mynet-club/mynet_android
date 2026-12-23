package club.mynet.gnb;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.Arrays;

public class QrDecoderTest {
    public static void main(String[] args) throws Exception {
        QrDecoder decoder = new QrDecoder();
        String value = "https://example.invalid/scan?node=123456789&test=" + "q".repeat(64);
        int w = 1920, h = 1080;
        byte[] frame = new byte[w*h];
        assert decoder.frame(frame, w, h) == null;
        for (int size : new int[]{180, 420, 940}) {
            BitMatrix code = new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size);
            for (boolean invert : new boolean[]{false, true}) {
                Arrays.fill(frame, (byte)(invert ? 55 : 185));
                for (int y = 0; y < size; y++) {
                    for (int x = 0; x < size; x++) {
                        int idx = ((h-size)/2+y)*w + (w-size)/2+x;
                        frame[idx] = (byte)((code.get(y, size-1-x) ^ invert) ? 55 : 185);
                    }
                }
                assert value.equals(decoder.frame(frame,w,h)) : size + " inverted=" + invert;
            }
        }
        System.out.println("7 QR checks passed");
    }
}
