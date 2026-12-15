package compat;

import static org.junit.Assert.assertEquals;

import java.util.Base64;

import com.github.tvbox.osc.util.urlhttp.internal.BrotliSource;

import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;
import okio.Source;

import org.junit.Test;

public class BrotliSourceRuntimeTest {
    @Test
    public void decodesKnownBrotliFixture() throws Exception {
        byte[] compressed = Base64.getDecoder().decode(
                "GxsA+EV3eF57nyhGSlNUuigUIHSYLJh6k9AVCP6eHA==");

        Source compressedSource = new Buffer().write(compressed);
        BufferedSource encoded = Okio.buffer(compressedSource);
        BufferedSource decoded = Okio.buffer(BrotliSource.create(encoded));
        try {
            assertEquals("qilin-brotli-runtime-fixture", decoded.readUtf8());
        } finally {
            decoded.close();
        }
    }
}
