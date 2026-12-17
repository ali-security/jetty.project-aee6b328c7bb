//
//  ========================================================================
//  Copyright (c) 1995-2018 Mort Bay Consulting Pty. Ltd.
//  ------------------------------------------------------------------------
//  All rights reserved. This program and the accompanying materials
//  are made available under the terms of the Eclipse Public License v1.0
//  and Apache License v2.0 which accompanies this distribution.
//
//      The Eclipse Public License is available at
//      http://www.eclipse.org/legal/epl-v10.html
//
//      The Apache License v2.0 is available at
//      http://www.opensource.org/licenses/apache2.0.php
//
//  You may elect to redistribute this code under either of these licenses.
//  ========================================================================
//

package org.eclipse.jetty.server;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.LeakTrackingByteBufferPool;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.eclipse.jetty.server.handler.gzip.GzipHandler;
import org.eclipse.jetty.server.handler.gzip.GzipHttpInputInterceptor;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.IO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class HttpInputTest
{
    private final Queue<String> _history = new LinkedBlockingQueue<>();
    private final Queue<String> _fillAndParseSimulate = new LinkedBlockingQueue<>();
    private final ReadListener _listener = new ReadListener()
    {
        @Override
        public void onError(Throwable t)
        {
            _history.add("l.onError:" + t);
        }

        @Override
        public void onDataAvailable() throws IOException
        {
            _history.add("l.onDataAvailable");
        }

        @Override
        public void onAllDataRead() throws IOException
        {
            _history.add("l.onAllDataRead");
        }
    };
    private HttpInput _in;

    public class TContent extends HttpInput.Content
    {
        private final String _content;

        public TContent(String content)
        {
            super(BufferUtil.toBuffer(content));
            _content = content;
        }

        @Override
        public void succeeded()
        {
            _history.add("Content succeeded " + _content);
            super.succeeded();
        }

        @Override
        public void failed(Throwable x)
        {
            _history.add("Content failed " + _content);
            super.failed(x);
        }
    }

    @BeforeEach
    public void before()
    {
        _in = new HttpInput(new HttpChannelState(new HttpChannel(null, new HttpConfiguration(), null, null)
        {
            @Override
            public void onAsyncWaitForContent()
            {
                _history.add("asyncReadInterested");
            }
        })
        {
            @Override
            public void onReadUnready()
            {
                _history.add("s.onReadUnready");
                super.onReadUnready();
            }

            @Override
            public boolean onReadPossible()
            {
                _history.add("s.onReadPossible");
                return super.onReadPossible();
            }

            @Override
            public boolean onContentAdded()
            {
                _history.add("s.onDataAvailable");
                return super.onContentAdded();
            }

            @Override
            public boolean onReadReady()
            {
                _history.add("s.onReadReady");
                return super.onReadReady();
            }
        })
        {
            @Override
            protected void produceContent() throws IOException
            {
                _history.add("produceContent " + _fillAndParseSimulate.size());

                for (String s = _fillAndParseSimulate.poll(); s != null; s = _fillAndParseSimulate.poll())
                {
                    if ("_EOF_".equals(s))
                        _in.eof();
                    else
                        _in.addContent(new TContent(s));
                }
            }

            @Override
            protected void blockForContent() throws IOException
            {
                _history.add("blockForContent");
                super.blockForContent();
            }
        };
    }

    @AfterEach
    public void after()
    {
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testEmpty() throws Exception
    {
        assertThat(_in.available(), equalTo(0));
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.isReady(), equalTo(true));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testRead() throws Exception
    {
        _in.addContent(new TContent("AB"));
        _in.addContent(new TContent("CD"));
        _fillAndParseSimulate.offer("EF");
        _fillAndParseSimulate.offer("GH");
        assertThat(_in.available(), equalTo(2));
        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.isReady(), equalTo(true));

        assertThat(_in.getContentConsumed(), equalTo(0L));
        assertThat(_in.read(), equalTo((int)'A'));
        assertThat(_in.getContentConsumed(), equalTo(1L));
        assertThat(_in.read(), equalTo((int)'B'));
        assertThat(_in.getContentConsumed(), equalTo(2L));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'C'));
        assertThat(_in.read(), equalTo((int)'D'));

        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'E'));
        assertThat(_in.read(), equalTo((int)'F'));

        assertThat(_history.poll(), equalTo("produceContent 2"));
        assertThat(_history.poll(), equalTo("Content succeeded EF"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'G'));
        assertThat(_in.read(), equalTo((int)'H'));

        assertThat(_history.poll(), equalTo("Content succeeded GH"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.getContentConsumed(), equalTo(8L));

        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testBlockingRead() throws Exception
    {
        new Thread(() ->
        {
            try
            {
                Thread.sleep(500);
                _in.addContent(new TContent("AB"));
            }
            catch (Throwable th)
            {
                th.printStackTrace();
            }
        }).start();

        assertThat(_in.read(), equalTo((int)'A'));

        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("blockForContent"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'B'));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testReadEOF() throws Exception
    {
        _in.addContent(new TContent("AB"));
        _in.addContent(new TContent("CD"));
        _in.eof();

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.available(), equalTo(2));
        assertThat(_in.isFinished(), equalTo(false));

        assertThat(_in.read(), equalTo((int)'A'));
        assertThat(_in.read(), equalTo((int)'B'));
        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'C'));
        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.read(), equalTo((int)'D'));
        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), nullValue());
        assertThat(_in.isFinished(), equalTo(false));

        assertThat(_in.read(), equalTo(-1));
        assertThat(_in.isFinished(), equalTo(true));

        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testReadEarlyEOF() throws Exception
    {
        _in.addContent(new TContent("AB"));
        _in.addContent(new TContent("CD"));
        _in.earlyEOF();

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.available(), equalTo(2));
        assertThat(_in.isFinished(), equalTo(false));

        assertThat(_in.read(), equalTo((int)'A'));
        assertThat(_in.read(), equalTo((int)'B'));

        assertThat(_in.read(), equalTo((int)'C'));
        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.read(), equalTo((int)'D'));

        assertThrows(EOFException.class, ()-> _in.read());
        assertTrue(_in.isFinished());

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testBlockingEOF() throws Exception
    {
        new Thread(() ->
        {
            try
            {
                Thread.sleep(500);
                _in.eof();
            }
            catch (Throwable th)
            {
                th.printStackTrace();
            }
        }).start();

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.read(), equalTo(-1));
        assertThat(_in.isFinished(), equalTo(true));

        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("blockForContent"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testAsyncEmpty() throws Exception
    {
        _in.setReadListener(_listener);
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testAsyncRead() throws Exception
    {
        _in.setReadListener(_listener);
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), nullValue());

        _in.addContent(new TContent("AB"));
        _fillAndParseSimulate.add("CD");

        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());
        _in.run();
        assertThat(_history.poll(), equalTo("l.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.read(), equalTo((int)'A'));

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.read(), equalTo((int)'B'));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_history.poll(), equalTo("produceContent 1"));
        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo((int)'C'));

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.read(), equalTo((int)'D'));
        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testAsyncEOF() throws Exception
    {
        _in.setReadListener(_listener);
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());

        _in.eof();
        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.read(), equalTo(-1));
        assertThat(_in.isFinished(), equalTo(true));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testAsyncReadEOF() throws Exception
    {
        _in.setReadListener(_listener);
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), nullValue());

        _in.addContent(new TContent("AB"));
        _fillAndParseSimulate.add("_EOF_");

        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        _in.run();
        assertThat(_history.poll(), equalTo("l.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.read(), equalTo((int)'A'));

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_in.read(), equalTo((int)'B'));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.isReady(), equalTo(true));
        assertThat(_history.poll(), equalTo("produceContent 1"));
        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isFinished(), equalTo(false));
        assertThat(_in.read(), equalTo(-1));
        assertThat(_in.isFinished(), equalTo(true));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(true));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testAsyncError() throws Exception
    {
        _in.setReadListener(_listener);
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), equalTo("s.onReadUnready"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(false));
        assertThat(_history.poll(), nullValue());

        _in.failed(new TimeoutException());
        assertThat(_history.poll(), equalTo("s.onDataAvailable"));
        assertThat(_history.poll(), nullValue());

        _in.run();
        assertThat(_in.isFinished(), equalTo(true));
        assertThat(_history.poll(), equalTo("l.onError:java.util.concurrent.TimeoutException"));
        assertThat(_history.poll(), nullValue());

        assertThat(_in.isReady(), equalTo(true));

        IOException e = assertThrows(IOException.class, ()->_in.read());
        assertThat(e.getCause(), instanceOf(TimeoutException.class));
        assertThat(_in.isFinished(), equalTo(true));

        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testRecycle() throws Exception
    {
        testAsyncRead();
        _in.recycle();
        testAsyncRead();
        _in.recycle();
        testReadEOF();
    }

    @Test
    public void testConsumeAll() throws Exception
    {
        _in.addContent(new TContent("AB"));
        _in.addContent(new TContent("CD"));
        _fillAndParseSimulate.offer("EF");
        _fillAndParseSimulate.offer("GH");
        assertThat(_in.read(), equalTo((int)'A'));

        assertFalse(_in.consumeAll());
        assertThat(_in.getContentConsumed(), equalTo(1L));
        assertThat(_in.getContentReceived(), equalTo(8L));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), equalTo("produceContent 2"));
        assertThat(_history.poll(), equalTo("Content succeeded EF"));
        assertThat(_history.poll(), equalTo("Content succeeded GH"));
        assertThat(_history.poll(), equalTo("produceContent 0"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testConsumeAllEOF() throws Exception
    {
        _in.addContent(new TContent("AB"));
        _in.addContent(new TContent("CD"));
        _fillAndParseSimulate.offer("EF");
        _fillAndParseSimulate.offer("GH");
        _fillAndParseSimulate.offer("_EOF_");
        assertThat(_in.read(), equalTo((int)'A'));

        assertTrue(_in.consumeAll());
        assertThat(_in.getContentConsumed(), equalTo(1L));
        assertThat(_in.getContentReceived(), equalTo(8L));

        assertThat(_history.poll(), equalTo("Content succeeded AB"));
        assertThat(_history.poll(), equalTo("Content succeeded CD"));
        assertThat(_history.poll(), equalTo("produceContent 3"));
        assertThat(_history.poll(), equalTo("Content succeeded EF"));
        assertThat(_history.poll(), equalTo("Content succeeded GH"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testBadGzipContentIsCompletedOnlyOnce() throws Exception
    {
        _in.addInterceptor(new GzipHttpInputInterceptor(null, 1024));
        TContent content = new TContent("not gzip content");

        // Simulate a producer (eg HTTP2Stream.notifyData) that
        // fails the content if adding it to the input throws.
        try
        {
            _in.addContent(content);
        }
        catch (Throwable x)
        {
            content.failed(x);
        }

        // The bad content is still retained by the input, so it must not be completed yet.
        assertThat(_history.poll(), nullValue());
        assertTrue(_in.isError());

        // The bad content is completed exactly once when consumed and recycled.
        assertFalse(_in.consumeAll());
        _in.recycle();
        assertThat(_history.poll(), equalTo("Content succeeded not gzip content"));
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testBadGzipContentFailsRead() throws Exception
    {
        _in.addInterceptor(new GzipHttpInputInterceptor(null, 1024));
        _fillAndParseSimulate.offer("not gzip content");

        IOException failure = assertThrows(IOException.class, () -> _in.read());
        assertThat(failure.getCause(), instanceOf(RuntimeException.class));
        assertThat(failure.getCause().getCause(), instanceOf(ZipException.class));
        assertTrue(_in.isFinished());
        assertTrue(_in.isError());

        assertThat(_history.poll(), equalTo("produceContent 1"));
        assertThat(_history.poll(), equalTo("Content succeeded not gzip content"));
        assertThat(_history.poll(), nullValue());

        // The bad content is not completed again when recycled.
        _in.recycle();
        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testFailedContentIsNotRetained() throws Exception
    {
        TContent content = new TContent("AB");
        _in.addContent(content);
        assertTrue(_in.hasContent());

        _in.failed(new TimeoutException());

        // The Content is offered again once the input is in error, so it is failed,
        // which releases its buffer.  A failed Content must not be retained as the
        // current content of the input.
        assertFalse(_in.addContent(content));
        assertThat(_history.poll(), equalTo("Content failed AB"));
        assertThat(_history.poll(), nullValue());
        assertFalse(_in.hasContent());
    }

    @Test
    public void testFailedContentIsNotReleasedTwice() throws Exception
    {
        TContent content = new TContent("AB");
        _in.addContent(content);
        _in.failed(new TimeoutException());

        assertFalse(_in.addContent(content));
        assertThat(_history.poll(), equalTo("Content failed AB"));

        // Recycling must not fail (and so release) the same Content a second time:
        // an unmatched release hands a pooled buffer that is still in use back to
        // the pool, corrupting and/or sharing data between requests.
        _in.recycle();
        assertThat("content released twice", _history.poll(), nullValue());
    }

    @Test
    public void testNoContentProducedAfterError() throws Exception
    {
        _fillAndParseSimulate.offer("AB");
        _in.failed(new TimeoutException());

        // Once in error, no attempt is made to produce more content: the error is
        // thrown rather than looping over content that can no longer be intercepted.
        IOException e = assertThrows(IOException.class, ()->_in.read());
        assertThat(e.getCause(), instanceOf(TimeoutException.class));

        assertThat(_history.poll(), nullValue());
    }

    @Test
    public void testBadGzipRequestContentIsNotReleasedTwice() throws Exception
    {
        LeakTrackingByteBufferPool bufferPool = new LeakTrackingByteBufferPool(new ArrayByteBufferPool());
        Server server = new Server();
        LocalConnector connector = new LocalConnector(server, null, null, bufferPool, -1, new HttpConnectionFactory());
        server.addConnector(connector);

        GzipHandler gzipHandler = new GzipHandler();
        gzipHandler.setInflateBufferSize(4096);
        gzipHandler.setHandler(new AbstractHandler()
        {
            @Override
            public void handle(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response)
                throws IOException, ServletException
            {
                baseRequest.setHandled(true);
                response.setContentType("text/plain");
                IO.copy(request.getInputStream(), response.getOutputStream());
            }
        });
        server.setHandler(gzipHandler);
        server.start();

        try
        {
            // Content-Encoding says gzip, but the body is not gzip at all.
            byte[] bytes = "this is not gzip content, not even a little bit".getBytes(StandardCharsets.UTF_8);

            HttpTester.Request request = HttpTester.newRequest();
            request.setMethod("POST");
            request.setURI("/echo");
            request.setVersion("HTTP/1.1");
            request.setHeader("Host", "tester");
            request.setHeader("Content-Type", "text/plain");
            request.setHeader("Content-Encoding", "gzip");
            request.setContent(bytes);

            HttpTester.Response response = HttpTester.parseResponse(connector.getResponse(request.generate()));

            assertNotNull(response);
            assertTrue(response.getStatus() >= 400, "status " + response.getStatus());

            // The content that could not be inflated must be released exactly once.  An
            // unmatched release means a pooled buffer was handed back while still in use,
            // corrupting and/or sharing data between requests.
            assertThat("leaked acquires", bufferPool.getLeakedAcquires(), equalTo(0L));
            assertThat("leaked releases", bufferPool.getLeakedReleases(), equalTo(0L));
        }
        finally
        {
            server.stop();
        }
    }

    /**
     * A request body that was received but only partially consumed by the application must never
     * be visible to the next request sent on the same (reused) connection.  With GZIP request
     * inflation enabled, the inflated remainder used to be retained across the recycling of the
     * HttpInput and was then prepended to the body of the following request.
     */
    @Test
    public void testUnconsumedGzipRequestContentIsNotPrependedToNextRequest() throws Exception
    {
        LeakTrackingByteBufferPool bufferPool = new LeakTrackingByteBufferPool(new ArrayByteBufferPool());
        Server server = new Server();
        LocalConnector connector = new LocalConnector(server,null,null,bufferPool,-1,new HttpConnectionFactory());
        server.addConnector(connector);

        GzipHandler gzipHandler = new GzipHandler();
        gzipHandler.setInflateBufferSize(4096);
        gzipHandler.setHandler(new AbstractHandler()
        {
            @Override
            public void handle(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response)
                throws IOException, ServletException
            {
                baseRequest.setHandled(true);
                response.setContentType("text/plain");
                if (target.startsWith("/partial"))
                {
                    // Read only the first few bytes and leave the rest of the (inflated) body unconsumed.
                    byte[] buffer = new byte[4];
                    int read = request.getInputStream().read(buffer);
                    response.getOutputStream().write(buffer,0,read);
                }
                else
                {
                    IO.copy(request.getInputStream(),response.getOutputStream());
                }
            }
        });
        server.setHandler(gzipHandler);
        server.start();

        try
        {
            // A single connection, used for two pipelined-but-sequential requests.
            LocalConnector.LocalEndPoint endPoint = connector.connect();

            StringBuilder leak = new StringBuilder();
            for (int i = 0; i < 64; i++)
                leak.append("LEAK");

            endPoint.addInput(gzipRequest("/partial","ABCD" + leak));
            HttpTester.Response partial = HttpTester.parseResponse(endPoint.getResponse());
            assertNotNull(partial);
            assertThat(partial.getStatus(),equalTo(200));
            assertThat(partial.getContent(),equalTo("ABCD"));

            // The unconsumed remainder must have been discarded, so the connection can be reused
            // and the next request must see only its own content.
            assertThat(partial.get("Connection"),nullValue());

            endPoint.addInput(gzipRequest("/echo","echo-me"));
            HttpTester.Response echo = HttpTester.parseResponse(endPoint.getResponse());
            assertNotNull(echo);
            assertThat(echo.getStatus(),equalTo(200));
            assertThat(echo.getContent(),equalTo("echo-me"));

            assertThat("leaked acquires",bufferPool.getLeakedAcquires(),equalTo(0L));
            assertThat("leaked releases",bufferPool.getLeakedReleases(),equalTo(0L));
        }
        finally
        {
            server.stop();
        }
    }

    private static ByteBuffer gzipRequest(String uri, String content) throws IOException
    {
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bout))
        {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        }
        byte[] body = bout.toByteArray();

        HttpTester.Request request = HttpTester.newRequest();
        request.setMethod("POST");
        request.setURI(uri);
        request.setVersion("HTTP/1.1");
        request.setHeader("Host","tester");
        request.setHeader("Content-Type","text/plain");
        request.setHeader("Content-Encoding","gzip");
        request.setContent(body);
        return request.generate();
    }
}
