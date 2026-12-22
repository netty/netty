/*
 * Copyright 2016 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package io.netty.handler.codec.smtp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.netty.util.ByteProcessor;
import io.netty.util.LeakPresenceDetector;
import io.netty.util.internal.UnstableApi;

import java.util.Iterator;
import java.util.List;
import java.util.RandomAccess;

/**
 * Encoder for SMTP requests.
 */
@UnstableApi
public final class SmtpRequestEncoder extends MessageToMessageEncoder<Object> {
    private static final int CRLF_SHORT = ('\r' << 8) | '\n';
    private static final byte SP = ' ';
    private static final ByteBuf DOT_CRLF_BUFFER = LeakPresenceDetector.staticInitializer(() ->
            Unpooled.unreleasableBuffer(Unpooled.directBuffer(3)
                    .writeByte('.').writeByte('\r').writeByte('\n')).asReadOnly());

    private final MailDataValidator mailDataValidator = new MailDataValidator();

    private boolean contentExpected;

    public SmtpRequestEncoder() {
        super(Object.class);
    }

    @Override
    public boolean acceptOutboundMessage(Object msg) throws Exception {
        return msg instanceof SmtpRequest || msg instanceof SmtpContent;
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, Object msg, List<Object> out) throws Exception {
        if (msg instanceof SmtpRequest) {
            final SmtpRequest req = (SmtpRequest) msg;
            if (contentExpected) {
                if (req.command().equals(SmtpCommand.RSET)) {
                    contentExpected = false;
                } else {
                    throw new IllegalStateException("SmtpContent expected");
                }
            }
            boolean release = true;
            final ByteBuf buffer = ctx.alloc().buffer();
            try {
                req.command().encode(buffer);
                boolean notEmpty = req.command() != SmtpCommand.EMPTY;
                writeParameters(req.parameters(), buffer, notEmpty);
                ByteBufUtil.writeShortBE(buffer, CRLF_SHORT);
                out.add(buffer);
                release = false;
                if (req.command().isContentExpected()) {
                    contentExpected = true;
                    mailDataValidator.reset();
                }
            } finally {
                if (release) {
                    buffer.release();
                }
            }
        }

        if (msg instanceof SmtpContent) {
            if (!contentExpected) {
                throw new IllegalStateException("No SmtpContent expected");
            }
            final boolean last = msg instanceof LastSmtpContent;
            final ByteBuf content = ((SmtpContent) msg).content();
            mailDataValidator.validate(content, last);
            out.add(content.retain());
            if (last) {
                out.add(DOT_CRLF_BUFFER.retainedDuplicate());
                contentExpected = false;
            }
        }
    }

    private static void writeParameters(List<CharSequence> parameters, ByteBuf out, boolean commandNotEmpty) {
        if (parameters.isEmpty()) {
            return;
        }
        if (commandNotEmpty) {
            out.writeByte(SP);
        }
        if (parameters instanceof RandomAccess) {
            final int sizeMinusOne = parameters.size() - 1;
            for (int i = 0; i < sizeMinusOne; i++) {
                ByteBufUtil.writeAscii(out, parameters.get(i));
                out.writeByte(SP);
            }
            ByteBufUtil.writeAscii(out, parameters.get(sizeMinusOne));
        } else {
            final Iterator<CharSequence> params = parameters.iterator();
            for (;;) {
                ByteBufUtil.writeAscii(out, params.next());
                if (params.hasNext()) {
                    out.writeByte(SP);
                } else {
                    break;
                }
            }
        }
    }

    /**
     * Checks the mail data of the {@code DATA} phase for the line endings and the dot escaping that
     * <a href="https://datatracker.ietf.org/doc/html/rfc5321#section-2.3.8">RFC 5321, Section 2.3.8</a> and
     * <a href="https://datatracker.ietf.org/doc/html/rfc5321#section-4.5.2">Section 4.5.2</a> require. The receiver
     * ends the mail data at the first line that holds only a dot and reads whatever follows as commands, and a
     * receiver that also accepts a bare CR or LF as a line ending sees line boundaries where this encoder sees
     * none. The state is kept across calls, so a sequence that straddles two {@link SmtpContent}s is covered too.
     */
    private static final class MailDataValidator implements ByteProcessor {

        // The mail data begins on a new line, so a dot in its first octet already ends it.
        private static final int LINE_START = 0;
        private static final int IN_LINE = 1;
        private static final int SEEN_CR = 2;
        private static final int SEEN_DOT = 3;
        private static final int SEEN_DOT_CR = 4;

        private int state = LINE_START;

        void reset() {
            state = LINE_START;
        }

        void validate(ByteBuf content, boolean last) {
            content.forEachByte(this);
            if (last && (state == SEEN_CR || state == SEEN_DOT_CR)) {
                // The dot that terminates the mail data follows this CR, so the CR is left without its LF.
                throw bareCr();
            }
        }

        @Override
        public boolean process(byte value) {
            switch (state) {
            case SEEN_CR:
                if (value != '\n') {
                    throw bareCr();
                }
                state = LINE_START;
                break;
            case SEEN_DOT_CR:
                if (value == '\n') {
                    throw new EncoderException("SMTP mail data must not contain a line that holds only a dot, "
                            + "it has to be escaped with a second dot");
                }
                throw bareCr();
            default:
                if (value == '\r') {
                    state = state == SEEN_DOT ? SEEN_DOT_CR : SEEN_CR;
                } else if (value == '\n') {
                    throw new EncoderException("SMTP mail data must not contain a LF that is not preceded by CR");
                } else if (value == '.' && state == LINE_START) {
                    state = SEEN_DOT;
                } else {
                    state = IN_LINE;
                }
                break;
            }
            return true;
        }

        private static EncoderException bareCr() {
            return new EncoderException("SMTP mail data must not contain a CR that is not followed by LF");
        }
    }
}
