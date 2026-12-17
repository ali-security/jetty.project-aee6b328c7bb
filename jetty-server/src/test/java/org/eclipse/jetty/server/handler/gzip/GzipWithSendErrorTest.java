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

package org.eclipse.jetty.server.handler.gzip;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.eclipse.jetty.util.IO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <p>Reproduction of the request smuggling / body injection reported as CVE-2020-27218.</p>
 * <p>When gzip request inflation is enabled and a handler responds without consuming
 * (all of) the request content, the un-consumed - and possibly already inflated -
 * content must never be visible to a subsequent request that reuses the same
 * connection.</p>
 */
public class GzipWithSendErrorTest
{
    private Server server;
    private LocalConnector connector;

    @BeforeEach
    public void setUp() throws Exception
    {
        server = new Server();
        connector = new LocalConnector(server);
        connector.setIdleTimeout(60000);
        server.addConnector(connector);

        GzipHandler gzipHandler = new GzipHandler();
        gzipHandler.setInflateBufferSize(4096);
        gzipHandler.setHandler(new EchoOrFailHandler());
        server.setHandler(gzipHandler);
        server.start();
    }

    @AfterEach
    public void tearDown() throws Exception
    {
        if (server != null)
            server.stop();
    }

    /**
     * Three requests on one connection: a normal echo, a request whose (gzip) body is
     * never read before {@code sendError}, then another normal echo.  The third request
     * must see exactly its own body.
     */
    @Test
    public void testGzipNormalErrorNormal() throws Exception
    {
        LocalConnector.LocalEndPoint endPoint = connector.connect();
        try
        {
            assertEcho(endPoint, "normal-A");

            HttpTester.Response response = send(endPoint, "/fail", "smuggled-B");
            assertThat("failing request status", response.getStatus(), is(HttpStatus.BAD_REQUEST_400));

            assertEcho(endPoint, "normal-C");
        }
        finally
        {
            endPoint.close();
        }
    }

    /**
     * As above, but the failing handler reads a single byte of the inflated content
     * first, so that the gzip interceptor is left holding a partially consumed
     * inflated chunk when the request completes.
     */
    @Test
    public void testGzipNormalPartiallyReadErrorNormal() throws Exception
    {
        LocalConnector.LocalEndPoint endPoint = connector.connect();
        try
        {
            assertEcho(endPoint, "normal-A");

            HttpTester.Response response = send(endPoint, "/partial", "smuggled-B");
            assertThat("failing request status", response.getStatus(), is(HttpStatus.BAD_REQUEST_400));

            assertEcho(endPoint, "normal-C");
        }
        finally
        {
            endPoint.close();
        }
    }

    /**
     * The failing handler is given more content than it will ever read and the client
     * lies about how much it will send, so the content cannot be consumed without
     * blocking.  The connection must then not be advertised as reusable.
     */
    @Test
    public void testGzipCantConsumeIsNotPersistent() throws Exception
    {
        LocalConnector.LocalEndPoint endPoint = connector.connect();
        try
        {
            byte[] body = gzip("smuggled-B");
            StringBuilder request = new StringBuilder();
            request.append("POST /fail HTTP/1.1\r\n");
            request.append("Host: localhost\r\n");
            request.append("Content-Type: text/plain\r\n");
            request.append("Content-Encoding: gzip\r\n");
            // Promise more content than is actually sent, so it can never be consumed.
            request.append("Content-Length: ").append(body.length + 100).append("\r\n");
            request.append("\r\n");

            endPoint.addInput(toBuffer(request.toString(), body));
            HttpTester.Response response = HttpTester.parseResponse(endPoint.getResponse());

            assertThat("response", response, notNullValue());
            assertThat(response.getStatus(), is(HttpStatus.BAD_REQUEST_400));
            assertThat("un-consumable content must close the connection",
                response.get("Connection"), containsString("close"));
        }
        finally
        {
            endPoint.close();
        }
    }

    private void assertEcho(LocalConnector.LocalEndPoint endPoint, String content) throws Exception
    {
        HttpTester.Response response = send(endPoint, "/submit", content);
        assertThat("echo status for " + content, response.getStatus(), is(HttpStatus.OK_200));
        // A leak of a previous request's (inflated) body would show up as extra content here.
        assertThat("echo content for " + content, response.getContent(), is(content));
    }

    private HttpTester.Response send(LocalConnector.LocalEndPoint endPoint, String path, String content) throws Exception
    {
        byte[] body = gzip(content);
        String header = "POST " + path + " HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Encoding: gzip\r\n" +
            "Content-Length: " + body.length + "\r\n" +
            "\r\n";

        endPoint.addInput(toBuffer(header, body));
        String rawResponse = endPoint.getResponse();
        assertThat("raw response for " + path, rawResponse, notNullValue());
        return HttpTester.parseResponse(rawResponse);
    }

    private static ByteBuffer toBuffer(String header, byte[] body)
    {
        byte[] headerBytes = header.getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer buffer = ByteBuffer.allocate(headerBytes.length + body.length);
        buffer.put(headerBytes);
        buffer.put(body);
        buffer.flip();
        return buffer;
    }

    private static byte[] gzip(String content) throws IOException
    {
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        try (GZIPOutputStream gzipOut = new GZIPOutputStream(bout))
        {
            gzipOut.write(content.getBytes(StandardCharsets.UTF_8));
            gzipOut.finish();
        }
        return bout.toByteArray();
    }

    private static class EchoOrFailHandler extends AbstractHandler
    {
        @Override
        public void handle(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException
        {
            baseRequest.setHandled(true);
            String path = baseRequest.getRequestURI();

            if (path.startsWith("/fail"))
            {
                // Intentionally do not read the request content.
                response.sendError(HttpStatus.BAD_REQUEST_400);
                return;
            }

            if (path.startsWith("/partial"))
            {
                // Read a single byte, leaving the rest of the inflated content unconsumed.
                request.getInputStream().read();
                response.sendError(HttpStatus.BAD_REQUEST_400);
                return;
            }

            response.setContentType("text/plain;charset=utf-8");
            byte[] content = IO.toString(request.getInputStream(), StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
            response.setContentLength(content.length);
            response.getOutputStream().write(content);
        }
    }
}
