package com.bantero.support;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 요청 줄을 가공 없이 보내는 최소 HTTP/1.1 클라이언트. {@code java.net.http.HttpClient} 는 경로를 정규화·거절할 수 있어
 * {@code ;}·{@code %2F}·{@code //} 같은 변형을 서버에 그대로 전달하지 못한다.
 * 항상 127.0.0.1 로 접속하고(local 프로파일은 그 주소에만 바인딩), Connection: close 로 EOF 까지 읽는다.
 */
public final class RawHttp {

    /** status 가 -1 이면 상태 줄을 받지 못한 것(연결이 먼저 끊김)이다. */
    public record Response(int status, Map<String, String> headers, String body, String raw) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public boolean reachedApp() {
            return header("X-Request-Id") != null; // RequestIdFilter 는 서블릿 필터라, 컨테이너가 먼저 거절한 요청에는 없다.
        }

        public boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    private final int port;

    public RawHttp(int port) {
        this.port = port;
    }

    public Response send(String method, String target, Map<String, String> headers, String body) throws IOException {
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
        head.append("Host: 127.0.0.1:").append(port).append("\r\n");
        head.append("Connection: close\r\n");
        headers.forEach((k, v) -> head.append(k).append(": ").append(v).append("\r\n"));
        boolean framed = headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("Content-Length") || k.equalsIgnoreCase("Transfer-Encoding"));
        if (body != null && !framed) { // 호출자가 Content-Length(거짓 값 포함)나 chunked 를 직접 정하면 따른다
            head.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        head.append("\r\n");

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            try {
                socket.getOutputStream().write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().write(payload);
                socket.getOutputStream().flush();
            } catch (SocketException closedEarly) {
                // 서버가 요청을 다 받기 전에 닫을 수 있다. 응답이 있으면 아래에서 읽는다.
            }
            return parse(readAll(socket.getInputStream()));
        }
    }

    /** chunked 본문: 각 조각을 청크로 보내고 0 청크로 끝낸다. 서버가 중간에 닫아도 받은 응답은 읽는다. */
    public Response sendChunked(String method, String target, Map<String, String> headers, java.util.List<String> chunks) throws IOException {
        StringBuilder body = new StringBuilder();
        for (String chunk : chunks) {
            body.append(Integer.toHexString(chunk.getBytes(StandardCharsets.UTF_8).length)).append("\r\n").append(chunk).append("\r\n");
        }
        body.append("0\r\n\r\n");
        Map<String, String> all = new LinkedHashMap<>(headers);
        all.put("Transfer-Encoding", "chunked");
        return send(method, target, all, body.toString());
    }

    public Response send(String method, String target) throws IOException {
        return send(method, target, Map.of(), null);
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (SocketException reset) {
            // 연결 재설정: 그때까지 받은 바이트만 쓴다.
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static Response parse(String raw) {
        int headEnd = raw.indexOf("\r\n\r\n");
        String head = headEnd < 0 ? raw : raw.substring(0, headEnd);
        String body = headEnd < 0 ? "" : raw.substring(headEnd + 4);
        String[] lines = head.split("\r\n");
        int status = -1;
        if (lines.length > 0 && lines[0].startsWith("HTTP/")) {
            String[] parts = lines[0].split(" ", 3);
            if (parts.length >= 2) {
                try {
                    status = Integer.parseInt(parts[1]);
                } catch (NumberFormatException ignored) {
                    // status 는 -1 로 남긴다.
                }
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                headers.merge(lines[i].substring(0, colon).toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim(), (a, b) -> a + ", " + b);
            }
        }
        return new Response(status, headers, body, raw);
    }
}
