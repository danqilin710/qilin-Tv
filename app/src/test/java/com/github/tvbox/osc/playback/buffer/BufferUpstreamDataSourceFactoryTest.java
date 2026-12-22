package com.github.tvbox.osc.playback.buffer;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class BufferUpstreamDataSourceFactoryTest {
    @Test
    public void acceptsMatchingPartialContentLength() throws Exception {
        assertEquals(100L, BufferUpstreamDataSourceFactory
                .validatePartialContentLength(100L, 100L));
    }

    @Test
    public void acceptsUnknownPartialContentLengthAndUsesContentRange() throws Exception {
        assertEquals(100L, BufferUpstreamDataSourceFactory
                .validatePartialContentLength(-1L, 100L));
    }

    @Test
    public void rejectsShorterPartialContentLength() throws Exception {
        assertMismatch(99L, 100L);
    }

    @Test
    public void rejectsLongerPartialContentLength() throws Exception {
        assertMismatch(101L, 100L);
    }

    @Test
    public void rejectsInvalidContentRangeLength() throws Exception {
        try {
            BufferUpstreamDataSourceFactory.validatePartialContentLength(-1L, -1L);
            fail("Expected IOException");
        } catch (IOException expected) {
            // Expected: malformed or overflowing Content-Range interval.
        }
    }

    private static void assertMismatch(long bodyLength, long rangeLength) throws Exception {
        try {
            BufferUpstreamDataSourceFactory.validatePartialContentLength(bodyLength, rangeLength);
            fail("Expected Content-Length / Content-Range mismatch");
        } catch (IOException expected) {
            // Expected: inconsistent HTTP 206 metadata must not be accepted.
        }
    }
}
