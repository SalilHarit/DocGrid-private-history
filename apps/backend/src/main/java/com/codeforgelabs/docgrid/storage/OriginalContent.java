package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.io.InputStream;

/**
 * Deferred access to original document bytes.
 *
 * Obtaining this handle does not open an input stream.
 * The consumer must close every successfully opened stream.
 * Opening the stream may fail with an IOException.
 */
@FunctionalInterface
public interface OriginalContent {

    InputStream openStream() throws IOException;
}
