/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.aws.sqs.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * A local HTTPS server standing in for SQS and a CONNECT proxy, for the tests.
 */
public final class StubServers {

    private StubServers() {
    }

    /**
     * A started HTTPS server.
     */
    public static final class Stub implements AutoCloseable {
        private final HttpServer server;

        private Stub(HttpServer server, HttpHandler handler) {
            this.server = server;
            server.createContext("/", exchange -> {
                try (InputStream in = exchange.getRequestBody()) {
                    in.readAllBytes();
                }
                handler.handle(exchange);
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "stub-server");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        public int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /**
     * A minimal HTTP CONNECT proxy: it records the CONNECT requests and tunnels the bytes to the requested host
     * and port, as a real forward proxy does for HTTPS.
     */
    public static final class ConnectProxy implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final List<String> connectTargets = new CopyOnWriteArrayList<>();
        private final List<String> proxyAuthorizations = new CopyOnWriteArrayList<>();

        public ConnectProxy() throws IOException {
            serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "stub-connect-proxy");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        public int port() {
            return serverSocket.getLocalPort();
        }

        /**
         * The {@code host:port} of every CONNECT request.
         */
        public List<String> connectTargets() {
            return connectTargets;
        }

        public List<String> proxyAuthorizations() {
            return proxyAuthorizations;
        }

        private void acceptLoop() {
            while (!serverSocket.isClosed()) {
                try {
                    Socket client = serverSocket.accept();
                    Thread handler = new Thread(() -> tunnel(client), "stub-connect-tunnel");
                    handler.setDaemon(true);
                    handler.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void tunnel(Socket client) {
            try (client) {
                InputStream in = client.getInputStream();
                String requestLine = readLine(in);
                String auth = null;
                for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
                    if (line.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                        auth = line.substring(20).trim();
                    }
                }
                String[] parts = requestLine.split(" ");
                if (!"CONNECT".equals(parts[0])) {
                    client.getOutputStream().write("HTTP/1.1 405 Method Not Allowed\r\n\r\n".getBytes());
                    return;
                }
                connectTargets.add(parts[1]);
                proxyAuthorizations.add(String.valueOf(auth));
                int colon = parts[1].lastIndexOf(':');
                try (Socket target = new Socket(parts[1].substring(0, colon),
                        Integer.parseInt(parts[1].substring(colon + 1)))) {
                    client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes());
                    client.getOutputStream().flush();
                    Thread upstream = new Thread(() -> pipe(client, target));
                    upstream.setDaemon(true);
                    upstream.start();
                    pipe(target, client);
                }
            } catch (IOException ignored) {
                // the client went away
            }
        }

        private static void pipe(Socket from, Socket to) {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
                to.shutdownOutput();
            } catch (IOException ignored) {
                // the peer closed the connection
            }
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            for (int c = in.read(); c != -1 && c != '\n'; c = in.read()) {
                if (c != '\r') {
                    line.append((char) c);
                }
            }
            return line.toString();
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }
    }

    public static HttpHandler respondWith(int status, String body) {
        return exchange -> respond(exchange, status, body);
    }

    public static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/x-amz-json-1.0");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * An HTTPS server using the test certificate ({@code CN=localhost}, SAN {@code DNS:localhost}).
     */
    public static Stub https(HttpHandler handler) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = StubServers.class.getResourceAsStream("/tls/server.p12")) {
            keyStore.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        return new Stub(server, handler);
    }
}
