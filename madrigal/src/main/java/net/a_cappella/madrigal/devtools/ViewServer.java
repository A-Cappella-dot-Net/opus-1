/*
 * Copyright (c) 2026. Vladimir Ivanov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.a_cappella.madrigal.devtools;

import net.a_cappella.continuo.ShutdownHook;
import net.a_cappella.presto.ps.PrestoClient;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class ViewServer {
    private static final Logger log = LoggerFactory.getLogger(ViewServer.class);

    public final PrestoClient _client;
    public final ScheduledExecutorService _scheduler = Executors.newScheduledThreadPool(1);
    public final HandlersBySession _handlersBySession = new HandlersBySession();
    public final VsUserManager _userManager;
    public final Map<String, TokenInfo> _tokenStore = new ConcurrentHashMap<>();

    private final Server _server;

    public ViewServer(PrestoClient client) {
        _client = client;
        _server = new Server(8080);
        _userManager = new VsUserManager(client);

        ShutdownHook.registerShutdownAction(() -> stop());
    }

    public void init() throws Exception {
        _client.waitUntilInitialized();

        _userManager.start();
        _scheduler.scheduleAtFixedRate(
                () -> _tokenStore.entrySet().removeIf(e -> e.getValue().isExpired()),
                30, 30, TimeUnit.SECONDS);

        ResourceHandler staticFiles = new ResourceHandler();
        staticFiles.setBaseResource(ResourceFactory.of(staticFiles)
                .newResource(ViewServer.class.getClassLoader().getResource("static")));
        staticFiles.setDirAllowed(false);

        WebSocketUpgradeHandler webSocket = WebSocketUpgradeHandler.from(_server, container ->
                container.addMapping("/ws", (request, response, callback) -> {
                    String origin = request.getHeaders().get(HttpHeader.ORIGIN);
                    String host = request.getHeaders().get(HttpHeader.HOST);
                    if (!isAllowedOrigin(origin, host)) {
                        log.warn("Rejected WebSocket connection from origin '{}' (host '{}')", origin, host);
                        Response.writeError(request, response, callback, HttpStatus.FORBIDDEN_403);
                        return null;
                    }
                    return new SessionHandler(this);
                }));
        // requests that are not for /ws fall through to the static files
        webSocket.setHandler(staticFiles);

        _server.setHandler(webSocket);
        _server.start();
        _server.join();
    }

    private boolean isAllowedOrigin(String origin, String host) {
        if (origin == null || host == null) return false;
        // Strip scheme from origin (e.g. "http://localhost:8080" -> "localhost:8080")
        String originHost = origin.replaceFirst("^https?://", "");
        return originHost.equals(host);
    }

    public void stop() {
        log.info("Shutting down server...");
        _scheduler.shutdown();
        _handlersBySession.stop();
        try {
            _server.stop();
            log.info("Server stopped");
        } catch (Exception e) {
            log.error("", e);
        }
    }

}