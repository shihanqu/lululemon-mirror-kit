package dev.mirror.common;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tiny single-file HTTP/1.1 server (one request per connection). No dependencies. */
public final class MiniHttp {
    public interface Handler {
        Response handle(Request r) throws Exception;
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public static final class Request {
        public String method = "GET";
        public String path = "/";
        public final Map<String, String> query = new HashMap<>();
        public final Map<String, String> headers = new HashMap<>();
        public InputStream body;
        public long contentLength;
        public String remote = "";

        public String param(String k, String def) {
            String v = query.get(k);
            return v == null ? def : v;
        }

        /** Token from the X-Token header or ?token=, compared in constant time. */
        public boolean authed() {
            String t = headers.get("x-token");
            if (t == null) t = query.get("token");
            if (t == null) return false;
            return MessageDigest.isEqual(t.getBytes(UTF8), Secrets.TOKEN.getBytes(UTF8));
        }

        public byte[] readBody(int max) throws IOException {
            if (contentLength > max) throw new IOException("body too large");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    public static final class Response {
        public int status = 200;
        public String type = "text/plain; charset=utf-8";
        public byte[] body = new byte[0];

        public static Response json(JSONObject o) {
            Response r = new Response();
            r.type = "application/json";
            try {
                r.body = o.toString(2).getBytes(UTF8);
            } catch (Exception e) {
                r.body = o.toString().getBytes(UTF8);
            }
            return r;
        }

        public static Response json(int status, JSONObject o) {
            Response r = json(o);
            r.status = status;
            return r;
        }

        public static Response text(int status, String s) {
            Response r = new Response();
            r.status = status;
            r.body = (s + "\n").getBytes(UTF8);
            return r;
        }

        public static Response bytes(String type, byte[] b) {
            Response r = new Response();
            r.type = type;
            r.body = b;
            return r;
        }
    }

    private final int port;
    private final Handler handler;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private volatile boolean running;
    private ServerSocket server;

    public MiniHttp(int port, Handler handler) {
        this.port = port;
        this.handler = handler;
    }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "http-" + port);
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(port));
                RingLog.add("http: listening on " + port);
                while (running) {
                    final Socket s = server.accept();
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            serve(s);
                        }
                    });
                }
            } catch (IOException e) {
                if (!running) return;
                RingLog.add("http: " + port + " error " + e + "; retry in 3 s");
                try {
                    if (server != null) server.close();
                } catch (IOException ignored) {
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void serve(Socket s) {
        try {
            s.setSoTimeout(60000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            Request req = new Request();
            req.remote = String.valueOf(s.getInetAddress());
            String head = readHead(in);
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length < 2) throw new IOException("bad request line");
            req.method = first[0].toUpperCase(Locale.US);
            String target = first[1];
            int q = target.indexOf('?');
            req.path = q >= 0 ? target.substring(0, q) : target;
            if (q >= 0) {
                for (String kv : target.substring(q + 1).split("&")) {
                    if (kv.isEmpty()) continue;
                    int e = kv.indexOf('=');
                    String k = URLDecoder.decode(e >= 0 ? kv.substring(0, e) : kv, "UTF-8");
                    String v = e >= 0 ? URLDecoder.decode(kv.substring(e + 1), "UTF-8") : "";
                    req.query.put(k, v);
                }
            }
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    req.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                            lines[i].substring(c + 1).trim());
                }
            }
            String cl = req.headers.get("content-length");
            req.contentLength = cl == null ? 0 : Long.parseLong(cl);
            req.body = new Limited(in, req.contentLength);
            Response resp;
            try {
                resp = handler.handle(req);
            } catch (Throwable t) {
                RingLog.add("http: handler error on " + req.path + ": " + t);
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", String.valueOf(t));
                resp = Response.json(500, o);
            }
            if (resp == null) resp = Response.text(404, "not found");
            OutputStream out = s.getOutputStream();
            String hdr = "HTTP/1.1 " + resp.status + " " + reason(resp.status) + "\r\n"
                    + "Content-Type: " + resp.type + "\r\n"
                    + "Content-Length: " + resp.body.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes(UTF8));
            out.write(resp.body);
            out.flush();
        } catch (Throwable t) {
            RingLog.add("http: connection error: " + t);
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) throw new IOException("eof in header");
            bo.write(b);
            if (bo.size() > 16384) throw new IOException("header too large");
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') state++;
            else state = 0;
            if (state == 4) break;
        }
        String s = new String(bo.toByteArray(), UTF8);
        return s.substring(0, s.length() - 4);
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            default: return code >= 500 ? "Server Error" : "Status";
        }
    }

    /** Reads at most n bytes from the underlying stream. */
    private static final class Limited extends InputStream {
        private final InputStream in;
        private long left;

        Limited(InputStream in, long n) {
            this.in = in;
            this.left = n;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }
}
