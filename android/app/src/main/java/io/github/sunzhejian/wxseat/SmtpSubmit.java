package io.github.sunzhejian.wxseat;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.regex.Pattern;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class SmtpSubmit {
    static final Pattern QQ = Pattern.compile("[A-Za-z0-9_.-]+@(?:qq|foxmail)\\.com", Pattern.CASE_INSENSITIVE);
    private static final String HOST = "smtp.qq.com";
    private static final int PORT = 465;
    private static final int TIMEOUT = 10000;

    static void send(String address, String code, String subject, String body) throws IOException {
        if (!QQ.matcher(address).matches()) throw new IOException("请填写有效的 QQ 邮箱。");
        try (Socket connection = new Socket()) {
            connection.connect(new InetSocketAddress(HOST, PORT), TIMEOUT);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket tls = (SSLSocket) factory.createSocket(connection, HOST, PORT, true)) {
                tls.setSoTimeout(TIMEOUT);
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                exchange(new BufferedReader(new InputStreamReader(tls.getInputStream(), StandardCharsets.US_ASCII)),
                        new BufferedWriter(new OutputStreamWriter(tls.getOutputStream(), StandardCharsets.US_ASCII)),
                        address, code, subject, body);
            }
        }
    }

    static void exchange(BufferedReader input, BufferedWriter output, String address, String code,
                         String subject, String body) throws IOException {
        expect(input, 220);
        command(input, output, "EHLO localhost", 250);
        command(input, output, "AUTH LOGIN", 334);
        command(input, output, encode(address), 334);
        command(input, output, encode(code), 235);
        command(input, output, "MAIL FROM:<" + address + ">", 250);
        command(input, output, "RCPT TO:<" + address + ">", 250);
        command(input, output, "DATA", 354);
        output.write("From: " + address + "\r\nTo: " + address + "\r\n"
                + "Subject: =?UTF-8?B?" + encode(subject) + "?=\r\n"
                + "Date: " + DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n"
                + "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n");
        output.write(Base64.getMimeEncoder(76, new byte[]{13, 10})
                .encodeToString(body.getBytes(StandardCharsets.UTF_8)));
        output.write("\r\n.\r\n");
        output.flush();
        expect(input, 250);
        // 邮件已经被服务端接受，退出命令失败不应导致再发一封。
        try {
            output.write("QUIT\r\n");
            output.flush();
        } catch (IOException ignored) {}
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void command(BufferedReader input, BufferedWriter output, String command, int expected)
            throws IOException {
        output.write(command + "\r\n");
        output.flush();
        expect(input, expected);
    }

    private static void expect(BufferedReader input, int expected) throws IOException {
        for (int i = 0; i < 64; i++) {
            String line = input.readLine();
            if (line == null || line.length() < 3) break;
            String prefix = line.substring(0, 3);
            if (prefix.equals("535") || prefix.equals("534")) throw new AuthenticationFailed();
            if (!prefix.equals(Integer.toString(expected))) break;
            if (line.length() == 3 || line.charAt(3) == ' ') return;
            if (line.charAt(3) != '-') break;
        }
        throw new IOException("QQ SMTP 未接受请求。");
    }

    static final class AuthenticationFailed extends IOException {}
    private SmtpSubmit() {}
}
