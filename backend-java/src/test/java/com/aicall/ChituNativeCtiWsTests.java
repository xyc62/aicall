package com.aicall;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.ChituNativeCtiWsClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_native_cti_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class ChituNativeCtiWsTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ChituCtiClient chituCtiClient;

    @Autowired
    private ChituNativeCtiWsClient nativeWsClient;

    private MockRfc6455Server mockServer;

    @AfterEach
    void tearDown() throws Exception {
        nativeWsClient.applyConfig(Map.of("nativeWsEnabled", false));
        if (mockServer != null) {
            mockServer.close();
            mockServer = null;
        }
    }

    private Cookie loginAsAdmin() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123456\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return r.getResponse().getCookie("AICALL_SESSION");
    }

    @Test
    void monitorHangupModeTracks588AndReleasesCrmSeatVia203Scenario2() throws Exception {
        List<Map<String, Object>> receivedRequests = new CopyOnWriteArrayList<>();
        CountDownLatch hangupReceived = new CountDownLatch(1);

        mockServer = new MockRfc6455Server((text, sender) -> {
            try {
                Map<String, Object> env = objectMapper.readValue(text, new TypeReference<>() {});
                String type = String.valueOf(env.get("type"));
                if ("ping".equals(type)) {
                    sender.accept("{\"messageId\":3,\"thisDN\":\"" + env.get("thisDN") + "\"}");
                    return;
                }
                Map<String, Object> inner = objectMapper.readValue(String.valueOf(env.get("message")), new TypeReference<>() {});
                receivedRequests.add(inner);
                int msgId = ((Number) inner.get("messageId")).intValue();
                if (msgId == 100) {
                    sender.accept("{\"messageId\":580,\"thisDN\":\"" + inner.get("thisDN") + "\",\"state\":1}");
                } else if (msgId == 266) {
                    // Simulate CRM seat 10004_1001 currently talking to 13800138000 with CTI callID cti-crm-7788
                    sender.accept("{\"messageId\":588,\"agentDN\":\"10004_1001\",\"monitorExtension\":\"1001\","
                            + "\"agentState\":2,\"reasonCode\":1,\"callID\":\"cti-crm-7788\",\"callType\":3,"
                            + "\"otherDN\":\"13800138000\",\"thisDN\":\"" + inner.get("thisDN") + "\"}");
                } else if (msgId == 203) {
                    hangupReceived.countDown();
                }
            } catch (Exception ignored) {
            }
        });

        String wsUrl = "ws://127.0.0.1:" + mockServer.getPort() + "/websocket";
        Cookie admin = loginAsAdmin();

        // Save config via AdminConfigController (triggers nativeWsClient.refreshFromConfig)
        mockMvc.perform(put("/api/v1/admin/configs/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", false,
                                "nativeWsEnabled", true,
                                "nativeWsMode", "monitor_hangup",
                                "nativeWsUrl", wsUrl,
                                "monitorSeatDn", "10004_9900",
                                "monitorTargetSeats", "10004_1001"
                        ))))
                .andExpect(status().isOk());

        // Wait briefly for 100 -> 580 -> 266 -> 588 handshake
        waitUntil(() -> nativeWsClient.findMonitoredCall("10004_1001", "1001", "13800138000") != null, 4000);
        ChituNativeCtiWsClient.MonitoredCall mc = nativeWsClient.findMonitoredCall("10004_1001", "1001", "13800138000");
        assertThat(mc).isNotNull();
        assertThat(mc.callId()).isEqualTo("cti-crm-7788");

        // Phone-mismatch anti-false-hangup: if a different caller is queried for seat 10004_1001, MUST NOT return cti-crm-7788
        assertThat(nativeWsClient.findMonitoredCall("10004_1001", "1001", "13999999999")).isNull();

        // Trigger remote hangup WITHOUT knowing CTI callID (resolved automatically from 588!)
        ChituCtiClient.ActionResult res = chituCtiClient.hangup("1001", "10004_1001", "", "13800138000");
        assertThat(res.accepted()).isTrue();
        assertThat(res.dataId()).isEqualTo("cti-crm-7788");
        assertThat(hangupReceived.await(3, TimeUnit.SECONDS)).isTrue();

        Map<String, Object> req203 = receivedRequests.stream()
                .filter(m -> Integer.valueOf(203).equals(m.get("messageId")))
                .findFirst().orElseThrow();
        assertThat(req203.get("thisDN")).isEqualTo("10004_9900");
        assertThat(req203.get("otherDN")).isEqualTo("10004_1001");
        assertThat(req203.get("callID")).isEqualTo("cti-crm-7788");

        // Verify live status endpoint & health probe
        MvcResult stRes = mockMvc.perform(get("/api/v1/admin/cti/status").cookie(admin))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode stData = objectMapper.readTree(stRes.getResponse().getContentAsString()).path("data");
        assertThat(stData.path("loggedInCount").asInt()).isEqualTo(1);
        assertThat(stData.path("monitoredActiveCalls").asInt()).isEqualTo(1);

        MvcResult probeRes = mockMvc.perform(post("/api/v1/admin/health/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "nativeWsEnabled", true,
                                "nativeWsMode", "monitor_hangup",
                                "nativeWsUrl", wsUrl,
                                "monitorSeatDn", "10004_9900"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(probeRes.getResponse().getContentAsString()).path("data").path("ok").asBoolean()).isTrue();
    }

    @Test
    void dedicatedAiModeDialsTransfersAndHangsUpVia200_215_203() throws Exception {
        List<Map<String, Object>> receivedRequests = new CopyOnWriteArrayList<>();
        CountDownLatch hangupReceived = new CountDownLatch(1);

        mockServer = new MockRfc6455Server((text, sender) -> {
            try {
                Map<String, Object> env = objectMapper.readValue(text, new TypeReference<>() {});
                if ("ping".equals(env.get("type"))) return;
                Map<String, Object> inner = objectMapper.readValue(String.valueOf(env.get("message")), new TypeReference<>() {});
                receivedRequests.add(inner);
                int msgId = ((Number) inner.get("messageId")).intValue();
                if (msgId == 100) {
                    sender.accept("{\"messageId\":580,\"thisDN\":\"" + inner.get("thisDN") + "\",\"state\":1}");
                } else if (msgId == 200) {
                    sender.accept("{\"messageId\":505,\"thisDN\":\"" + inner.get("thisDN")
                            + "\",\"otherDN\":\"" + inner.get("otherDN") + "\",\"callID\":\"cti-ai-9901\"}");
                } else if (msgId == 215) {
                    sender.accept("{\"messageId\":8888,\"referenceID\":5,\"thisDN\":\"" + inner.get("thisDN") + "\"}");
                } else if (msgId == 203) {
                    hangupReceived.countDown();
                }
            } catch (Exception ignored) {
            }
        });

        String wsUrl = "ws://127.0.0.1:" + mockServer.getPort() + "/websocket";
        Cookie admin = loginAsAdmin();

        mockMvc.perform(put("/api/v1/admin/configs/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", false,
                                "nativeWsEnabled", true,
                                "nativeWsMode", "dedicated_ai",
                                "nativeWsUrl", wsUrl,
                                "nativeTenantId", "10004",
                                "nativeTransferIsHold", "2"
                        ))))
                .andExpect(status().isOk());

        ChituCtiClient.DialResult dial = chituCtiClient.dialOutbound("2001", "10004_2001", "13900139000", "call-local-1", "");
        assertThat(dial.accepted()).isTrue();
        assertThat(dial.externalCallId()).isEqualTo("cti-ai-9901");

        Map<String, Object> req200 = receivedRequests.stream()
                .filter(m -> Integer.valueOf(200).equals(m.get("messageId")))
                .findFirst().orElseThrow();
        assertThat(req200.get("thisDN")).isEqualTo("10004_2001");
        assertThat(req200.get("otherDN")).isEqualTo("13900139000");
        assertThat(((Map<?, ?>) req200.get("attachDatas")).get("cti-tenant-id")).isEqualTo("10004");

        ChituCtiClient.ActionResult xfer = chituCtiClient.transfer("2001", "10004_2001", "10004_1001", "cti-ai-9901", "13900139000");
        assertThat(xfer.accepted()).isTrue();

        Map<String, Object> req215 = receivedRequests.stream()
                .filter(m -> Integer.valueOf(215).equals(m.get("messageId")))
                .findFirst().orElseThrow();
        assertThat(req215.get("otherDN")).isEqualTo("10004_1001");
        assertThat(req215.get("phoneNumber")).isEqualTo("13900139000");
        assertThat(((Map<?, ?>) req215.get("attachDatas")).get("isHold")).isEqualTo("2");

        ChituCtiClient.ActionResult hang = chituCtiClient.hangup("2001", "10004_2001", "cti-ai-9901", "13900139000");
        assertThat(hang.accepted()).isTrue();
        assertThat(hangupReceived.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void seatConflictError34And4500HaltReconnectAndSsrfIsBlocked() throws Exception {
        mockServer = new MockRfc6455Server((text, sender) -> {
            try {
                Map<String, Object> env = objectMapper.readValue(text, new TypeReference<>() {});
                Map<String, Object> inner = objectMapper.readValue(String.valueOf(env.get("message")), new TypeReference<>() {});
                if (Integer.valueOf(100).equals(inner.get("messageId"))) {
                    // Simulate seat already logged in on CRM (errorCode 34)
                    sender.accept("{\"messageId\":9999,\"errorMessageId\":100,\"errorCode\":34,\"errorMessage\":\"坐席已签入\"}");
                }
            } catch (Exception ignored) {
            }
        });

        String wsUrl = "ws://127.0.0.1:" + mockServer.getPort() + "/websocket";
        nativeWsClient.applyConfig(Map.of(
                "nativeWsEnabled", true,
                "nativeWsMode", "monitor_hangup",
                "nativeWsUrl", wsUrl,
                "monitorSeatDn", "10004_1001"
        ));

        waitUntil(() -> {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = (List<Map<String, Object>>) nativeWsClient.statusSnapshot().get("sessions");
            return !list.isEmpty() && Boolean.TRUE.equals(list.get(0).get("conflictHalted"));
        }, 4000);

        // 1. Verify errorCode=34 halts reconnect
        ChituCtiClient.ActionResult hang = chituCtiClient.hangup("1001", "10004_1001", "c1", "13800138000");
        assertThat(hang.accepted()).isFalse();
        assertThat(hang.code()).isEqualTo(34);
        assertThat(hang.message()).contains("顶号");

        // 2. Verify messageId=4500 (reason=1: logged in elsewhere on CRM) also halts reconnect immediately
        mockServer.close();
        mockServer = new MockRfc6455Server((text, sender) -> {
            try {
                Map<String, Object> env = objectMapper.readValue(text, new TypeReference<>() {});
                Map<String, Object> inner = objectMapper.readValue(String.valueOf(env.get("message")), new TypeReference<>() {});
                if (Integer.valueOf(100).equals(inner.get("messageId"))) {
                    sender.accept("{\"messageId\":580,\"thisDN\":\"" + inner.get("thisDN") + "\",\"state\":1}");
                    sender.accept("{\"messageId\":4500,\"reason\":1,\"thisDN\":\"" + inner.get("thisDN") + "\",\"extension\":\"1001\"}");
                }
            } catch (Exception ignored) {
            }
        });
        String wsUrl4500 = "ws://127.0.0.1:" + mockServer.getPort() + "/websocket";
        nativeWsClient.applyConfig(Map.of(
                "nativeWsEnabled", true,
                "nativeWsMode", "monitor_hangup",
                "nativeWsUrl", wsUrl4500,
                "monitorSeatDn", "10004_1001"
        ));
        waitUntil(() -> {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = (List<Map<String, Object>>) nativeWsClient.statusSnapshot().get("sessions");
            return !list.isEmpty() && Boolean.TRUE.equals(list.get(0).get("conflictHalted"));
        }, 4000);
        assertThat(String.valueOf(((List<Map<String, Object>>) nativeWsClient.statusSnapshot().get("sessions")).get(0).get("status")))
                .contains("4500");

        // 3. SSRF & protocol check on nativeWsUrl via AdminConfigController
        Cookie admin = loginAsAdmin();
        mockMvc.perform(put("/api/v1/admin/configs/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "nativeWsEnabled", true,
                                "nativeWsUrl", "ws://169.254.169.254/websocket"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        // Reject http:// on nativeWsUrl (must be ws:// or wss://)
        mockMvc.perform(put("/api/v1/admin/configs/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "nativeWsEnabled", true,
                                "nativeWsUrl", "http://127.0.0.1:8097/websocket"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        // 4. Changing nativeWsUrl while OpenAPI apiKey/apiSecret remain masked (********) must NOT fail probe with 422
        mockMvc.perform(put("/api/v1/admin/configs/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "baseUrl", "https://crm.example.com",
                                "apiKey", "real-key",
                                "apiSecret", "real-secret",
                                "nativeWsEnabled", false
                        ))))
                .andExpect(status().isOk());

        MvcResult probeMasked = mockMvc.perform(post("/api/v1/admin/health/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "baseUrl", "https://crm.example.com",
                                "apiKey", "********",
                                "apiSecret", "********",
                                "nativeWsEnabled", true,
                                "nativeWsMode", "monitor_hangup",
                                "nativeWsUrl", wsUrl4500,
                                "monitorSeatDn", "10004_9900"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(probeMasked.getResponse().getContentAsString()).path("data").path("ok").asBoolean()).isTrue();
    }

    private void waitUntil(Callable<Boolean> condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.call())) return;
            Thread.sleep(40);
        }
        assertThat(condition.call()).isTrue();
    }

    /**
     * Minimal RFC-6455 text-frame WebSocket server for deterministic local CTI protocol integration tests.
     */
    private static final class MockRfc6455Server implements AutoCloseable {
        private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        private final ServerSocket serverSocket;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile boolean running = true;

        MockRfc6455Server(BiConsumer<String, java.util.function.Consumer<String>> onMessage) throws IOException {
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            pool.submit(() -> {
                while (running) {
                    try {
                        Socket sock = serverSocket.accept();
                        pool.submit(() -> handleClient(sock, onMessage));
                    } catch (IOException ignored) {
                    }
                }
            });
        }

        int getPort() {
            return serverSocket.getLocalPort();
        }

        private void handleClient(Socket sock, BiConsumer<String, java.util.function.Consumer<String>> onMessage) {
            try (sock) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                // Read HTTP headers byte-by-byte until \r\n\r\n so we never over-buffer WS frames
                ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
                int prev3 = 0, prev2 = 0, prev1 = 0, cur;
                while ((cur = in.read()) >= 0) {
                    hdrBuf.write(cur);
                    if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && cur == '\n') break;
                    prev3 = prev2;
                    prev2 = prev1;
                    prev1 = cur;
                }
                String key = null;
                for (String line : hdrBuf.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                        key = line.substring(line.indexOf(':') + 1).trim();
                    }
                }
                if (key == null) return;
                byte[] sha1 = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
                String accept = Base64.getEncoder().encodeToString(sha1);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                final Object writeLock = new Object();
                java.util.function.Consumer<String> sender = msg -> {
                    synchronized (writeLock) {
                        try {
                            writeTextFrame(out, msg);
                        } catch (IOException ignored) {
                        }
                    }
                };

                while (running && !sock.isClosed()) {
                    int b0 = in.read();
                    if (b0 < 0) break;
                    int opcode = b0 & 0x0F;
                    int b1 = in.read();
                    if (b1 < 0) break;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;
                    if (len == 126) {
                        len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
                    }
                    byte[] mask = new byte[4];
                    if (masked) readFully(in, mask);
                    byte[] payload = new byte[(int) len];
                    readFully(in, payload);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                    }
                    if (opcode == 0x8) {
                        break;
                    } else if (opcode == 0x1) {
                        onMessage.accept(new String(payload, StandardCharsets.UTF_8), sender);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private static void readFully(InputStream in, byte[] buf) throws IOException {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) throw new EOFException();
                off += r;
            }
        }

        private static void writeTextFrame(OutputStream out, String text) throws IOException {
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            out.write(0x81);
            if (data.length < 126) {
                out.write(data.length);
            } else {
                out.write(126);
                out.write((data.length >> 8) & 0xFF);
                out.write(data.length & 0xFF);
            }
            out.write(data);
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            serverSocket.close();
            pool.shutdownNow();
        }
    }
}
