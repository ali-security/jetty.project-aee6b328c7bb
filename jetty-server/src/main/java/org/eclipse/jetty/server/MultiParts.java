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

import java.io.Closeable;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import javax.servlet.MultipartConfigElement;
import javax.servlet.ServletInputStream;
import javax.servlet.http.Part;

import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.MultiPartFormInputStream;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.ContextHandler.Context;
import org.eclipse.jetty.util.MultiMap;
import org.eclipse.jetty.util.MultiPartInputStreamParser;
import org.eclipse.jetty.util.MultiPartInputStreamParser.NonCompliance;
import org.eclipse.jetty.util.QuotedStringTokenizer;
import org.eclipse.jetty.util.ReadLineInputStream;


/*
 * Used to switch between the old and new implementation of MultiPart Form InputStream Parsing.
 * The new implementation is preferred will be used as default unless specified otherwise constructor.
 */
public interface MultiParts extends Closeable
{   
    public Collection<Part> getParts();
    public Part getPart(String name);
    public boolean isEmpty();
    public ContextHandler.Context getContext();
    
    
    public class MultiPartsHttpParser implements MultiParts
    {   
        private static final int DEFAULT_MAX_FORM_KEYS = 1000;

        private final MultiPartFormInputStream _httpParser;
        private final ContextHandler.Context _context;
        private final int _maxParts;

        public MultiPartsHttpParser(InputStream in, String contentType, MultipartConfigElement config, File contextTmpDir, Request request) throws IOException
        {
            this(in, contentType, config, contextTmpDir, request, DEFAULT_MAX_FORM_KEYS);
        }

        /**
         * @param in Request input stream
         * @param contentType Content-Type header
         * @param config MultipartConfigElement
         * @param contextTmpDir javax.servlet.context.tempdir
         * @param request the request
         * @param maxParts the maximum number of parts that can be parsed from the multipart content (0 for no parts allowed, -1 for unlimited parts).
         * @throws IOException if unable to parse the parts
         */
        public MultiPartsHttpParser(InputStream in, String contentType, MultipartConfigElement config, File contextTmpDir, Request request, int maxParts) throws IOException
        {
            _httpParser = new MultiPartFormInputStream(PartLimitInputStream.wrap(in, contentType, maxParts), contentType, config, contextTmpDir);
            _context = request.getContext();
            _maxParts = maxParts;
            _httpParser.getParts();
        }

        @Override
        public Collection<Part> getParts() 
        {
            Collection<Part> parts;
            try
            {
                parts = _httpParser.getParts();
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
            if (_maxParts >= 0 && parts.size() > _maxParts)
                throw new IllegalStateException(String.format("Form with too many parts [%d > %d]", parts.size(), _maxParts));
            return parts;
        }

        @Override
        public Part getPart(String name) {
            try
            {
                return _httpParser.getPart(name);
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void close()
        {
            _httpParser.deleteParts();
        }

        @Override
        public boolean isEmpty()
        {
            return _httpParser.isEmpty();
        }

        @Override
        public Context getContext()
        {
            return _context;
        }

        /**
         * <p>An {@link InputStream} that counts the parts of the multipart content as it is read by
         * {@link MultiPartFormInputStream}, and fails the read with an {@link IllegalStateException}
         * as soon as the content has more than {@code maxParts} parts.</p>
         * <p>Every part starts with a delimiter, which is {@code "--" + boundary} found either at the
         * very start of the content or after a CR or a LF, and which is not followed by {@code "--"}
         * (that is the close delimiter, after which nothing more is parsed).</p>
         */
        private static class PartLimitInputStream extends FilterInputStream
        {
            private final byte[] _delimiter;
            private final int _maxParts;
            private int _numParts;
            // Number of delimiter bytes matched at the start of the current line, or -1 if the current line cannot be a delimiter.
            private int _matched;
            // Number of '-' seen after a matched delimiter, or -1 if no delimiter has just been matched.
            private int _dashes = -1;
            private boolean _closed;

            static InputStream wrap(InputStream in, String contentType, int maxParts)
            {
                if (in == null || maxParts < 0 || contentType == null)
                    return in;
                // A finished stream must be seen as such by the parser, which then has nothing to parse.
                if (in instanceof ServletInputStream && ((ServletInputStream)in).isFinished())
                    return in;
                return new PartLimitInputStream(in, contentType, maxParts);
            }

            private PartLimitInputStream(InputStream in, String contentType, int maxParts)
            {
                super(in);
                _maxParts = maxParts;

                // Extract the boundary the same way MultiPartFormInputStream does.
                String boundary = "";
                int bstart = contentType.indexOf("boundary=");
                if (bstart >= 0)
                {
                    int bend = contentType.indexOf(";", bstart);
                    bend = (bend < 0 ? contentType.length() : bend);
                    String nameEqualsValue = contentType.substring(bstart, bend);
                    String value = QuotedStringTokenizer.unquoteOnly(nameEqualsValue.substring(nameEqualsValue.indexOf('=') + 1).trim());
                    boundary = QuotedStringTokenizer.unquote(value.trim());
                }
                _delimiter = ("--" + boundary).getBytes(StandardCharsets.US_ASCII);
            }

            @Override
            public int read() throws IOException
            {
                checkMaxParts();
                int b = super.read();
                if (b >= 0)
                    scan(b);
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException
            {
                checkMaxParts();
                int read = super.read(b, off, len);
                for (int i = 0; i < read; i++)
                {
                    scan(b[off + i] & 0xFF);
                }
                return read;
            }

            @Override
            public long skip(long n) throws IOException
            {
                // Skipped bytes must be scanned for delimiters too.
                if (n <= 0)
                    return 0;
                byte[] skipped = new byte[(int)Math.min(n, 4096)];
                return Math.max(0, read(skipped, 0, skipped.length));
            }

            @Override
            public boolean markSupported()
            {
                return false;
            }

            private void scan(int b)
            {
                if (_closed)
                    return;

                if (_dashes >= 0)
                {
                    // A delimiter has been matched, it starts a new part unless it is the close delimiter.
                    if (b == '-')
                    {
                        if (_dashes == 1)
                        {
                            _dashes = -1;
                            _closed = true;
                            return;
                        }
                        _dashes = 1;
                        return;
                    }
                    _dashes = -1;
                    _numParts++;
                    checkMaxParts();
                }

                if (_matched >= 0 && b == (_delimiter[_matched] & 0xFF))
                {
                    if (++_matched == _delimiter.length)
                    {
                        _matched = -1;
                        _dashes = 0;
                    }
                }
                else if (b == '\r' || b == '\n')
                {
                    _matched = 0;
                }
                else
                {
                    _matched = -1;
                }
            }

            private void checkMaxParts()
            {
                if (_numParts > _maxParts)
                    throw new IllegalStateException(String.format("Form with too many parts [%d > %d]", _numParts, _maxParts));
            }
        }
    }
    
    
    @SuppressWarnings("deprecation") 
    public class MultiPartsUtilParser implements MultiParts
    {   
        private static final int DEFAULT_MAX_FORM_KEYS = 1000;

        private final MultiPartInputStreamParser _utilParser;
        private final ContextHandler.Context _context;
        private final int _maxParts;

        public MultiPartsUtilParser(InputStream in, String contentType, MultipartConfigElement config, File contextTmpDir, Request request) throws IOException
        {
            this(in, contentType, config, contextTmpDir, request, DEFAULT_MAX_FORM_KEYS);
        }

        /**
         * @param in Request input stream
         * @param contentType Content-Type header
         * @param config MultipartConfigElement
         * @param contextTmpDir javax.servlet.context.tempdir
         * @param request the request
         * @param maxParts the maximum number of parts that can be parsed from the multipart content (0 for no parts allowed, -1 for unlimited parts).
         * @throws IOException if unable to parse the parts
         */
        public MultiPartsUtilParser(InputStream in, String contentType, MultipartConfigElement config, File contextTmpDir, Request request, int maxParts) throws IOException
        {
            if (maxParts < 0)
                _utilParser = new MultiPartInputStreamParser(in, contentType, config, contextTmpDir);
            else
                _utilParser = new PartLimitParser(in, contentType, config, contextTmpDir, maxParts);
            _context = request.getContext();
            _maxParts = maxParts;
            _utilParser.getParts();

            EnumSet<NonCompliance> nonComplianceWarnings = _utilParser.getNonComplianceWarnings();
            if (!nonComplianceWarnings.isEmpty())
            {
                @SuppressWarnings("unchecked")
                List<String> violations = (List<String>)request.getAttribute(HttpCompliance.VIOLATIONS_ATTR);
                if (violations==null)
                {
                    violations = new ArrayList<>();
                    request.setAttribute(HttpCompliance.VIOLATIONS_ATTR,violations);
                }

                for(NonCompliance nc : nonComplianceWarnings)
                    violations.add(nc.name()+": "+nc.getURL());
            }
        }

        @Override
        public Collection<Part> getParts()
        {
            Collection<Part> parts;
            try
            {
                parts = _utilParser.getParts();
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
            if (_maxParts >= 0 && parts.size() > _maxParts)
                throw new IllegalStateException(String.format("Form with too many parts [%d > %d]", parts.size(), _maxParts));
            return parts;
        }

        @Override
        public Part getPart(String name)
        {
            try
            {
                return _utilParser.getPart(name);
            }
            catch (IOException e)
            {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void close()
        {
            _utilParser.deleteParts();
        }

        @Override
        public boolean isEmpty()
        {
            return _utilParser.getParsedParts().isEmpty();
        }

        @Override
        public Context getContext()
        {
            return _context;
        }

        /**
         * <p>A {@link MultiPartInputStreamParser} that fails the parsing with an {@link IllegalStateException}
         * as soon as it is about to add more than {@code maxParts} parts.</p>
         * <p>The part delimiters cannot be counted on the raw content, because this parser also finds them
         * in base64 and quoted-printable encoded content. Instead, the map that {@code parse()} creates for
         * the parts, before it reads the first line of the content, is replaced by a {@link PartLimitMap}
         * when that line is read.</p>
         */
        private static class PartLimitParser extends MultiPartInputStreamParser
        {
            private final int _maxParts;

            PartLimitParser(InputStream in, String contentType, MultipartConfigElement config, File contextTmpDir, int maxParts)
            {
                super(in, contentType, config, contextTmpDir);
                _maxParts = maxParts;
                // _in is null if the input is already finished, in which case there is nothing to parse.
                if (_in != null)
                    _in = new PartLimitReadLineInputStream(in);
            }

            private class PartLimitReadLineInputStream extends ReadLineInputStream
            {
                PartLimitReadLineInputStream(InputStream in)
                {
                    super(in);
                }

                @Override
                public String readLine() throws IOException
                {
                    if (_parts != null && !(_parts instanceof PartLimitMap))
                        _parts = new PartLimitMap(_parts, _maxParts);
                    return super.readLine();
                }
            }
        }

        private static class PartLimitMap extends MultiMap<Part>
        {
            private final int _maxParts;
            private int _numParts;

            PartLimitMap(MultiMap<Part> parts, int maxParts)
            {
                _maxParts = maxParts;
                for (Map.Entry<String, List<Part>> entry : parts.entrySet())
                {
                    for (Part part : entry.getValue())
                    {
                        add(entry.getKey(), part);
                    }
                }
            }

            @Override
            public void add(String name, Part value)
            {
                // Check if we can create a new part.
                _numParts++;
                if (_maxParts >= 0 && _numParts > _maxParts)
                    throw new IllegalStateException(String.format("Form with too many parts [%d > %d]", _numParts, _maxParts));
                super.add(name, value);
            }
        }
    }
}
