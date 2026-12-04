package com.retrofm.android.telemetry

import android.net.Uri
import androidx.media3.common.ParserException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.upstream.Loader
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ioErrorName] must not depend on class names: R8 renames Media3's classes in a release build,
 * and the first field traces (2026-12-04) carried `error.type: "e31"`. The `e31` subclasses below
 * stand in for that renaming; a name read from the class would return "e31".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IoErrorNameTest {
    // No token here or anywhere in test output: a host only.
    private val spec = DataSpec(Uri.parse("https://stream.example.invalid/"))

    private class e31(cause: IOException, spec: DataSpec) : HttpDataSource.HttpDataSourceException(
        cause, spec, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, HttpDataSource.HttpDataSourceException.TYPE_OPEN
    )

    private class e32(spec: DataSpec) : HttpDataSource.HttpDataSourceException(
        spec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, HttpDataSource.HttpDataSourceException.TYPE_READ
    )

    @Test
    fun `the 2026-12-04 edge timeout is named by its cause, not by the renamed wrapper`() {
        assertEquals("SocketTimeoutException", ioErrorName(e31(SocketTimeoutException("connect timed out"), spec)))
        // The same chain as Media3 builds it for a connect timeout while OPENING.
        val real = HttpDataSource.HttpDataSourceException.createForIOException(
            SocketTimeoutException(), spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN
        )
        assertEquals("SocketTimeoutException", ioErrorName(real))
    }

    @Test
    fun `Media3's own refusals are named by type`() {
        assertEquals(
            "InvalidResponseCodeException",
            ioErrorName(HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), spec, ByteArray(0)))
        )
        assertEquals("InvalidContentTypeException", ioErrorName(HttpDataSource.InvalidContentTypeException("text/html", spec)))
        assertEquals("CleartextNotPermittedException", ioErrorName(HttpDataSource.CleartextNotPermittedException(IOException(), spec)))
        assertEquals("UnrecognizedInputFormatException", ioErrorName(UnrecognizedInputFormatException("html", Uri.EMPTY)))
        assertEquals("ParserException", ioErrorName(ParserException.createForMalformedContainer("bad", null)))
        assertEquals("UnexpectedLoaderException", ioErrorName(Loader.UnexpectedLoaderException(IllegalStateException())))
    }

    @Test
    fun `the JDK's network causes are named through any wrapper`() {
        assertEquals("UnknownHostException", ioErrorName(e31(UnknownHostException(), spec)))
        assertEquals("SSLException", ioErrorName(e31(SSLHandshakeException("x"), spec)))
        assertEquals("ConnectException", ioErrorName(e31(ConnectException(), spec)))
        assertEquals("NoRouteToHostException", ioErrorName(e31(NoRouteToHostException(), spec)))
        assertEquals("SocketException", ioErrorName(e31(SocketException(), spec)))
        assertEquals("EOFException", ioErrorName(e31(EOFException(), spec)))
    }

    @Test
    fun `a wrapper with no known cause is named by the wrapper's type`() {
        assertEquals("HttpDataSourceException", ioErrorName(e32(spec)))
        assertEquals("DataSourceException", ioErrorName(object : DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED) {}))
        assertEquals("IOException", ioErrorName(object : IOException() {}))
    }

    @Test
    fun `a cause chain that loops ends`() {
        val a = IOException()
        val b = IOException(a)
        a.initCause(b)
        assertEquals("IOException", ioErrorName(a))
    }
}
