package com.aicall;

import com.aicall.bridge.ChituNativeCtiWsClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_chitu_webhook_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.chitu.webhook-token=test-chitu-webhook-secret-999"
})
class ChituWebhookControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ChituNativeCtiWsClient nativeCtiWsClient;

    @Test
    void rejectsMissingOrInvalidWebhookToken() throws Exception {
        mockMvc.perform(post("/api/v1/webhook/chitu/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messageId\":505,\"callID\":\"c-unauth\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        mockMvc.perform(post("/api/v1/webhook/chitu/events")
                        .header("Authorization", "Bearer wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messageId\":505,\"callID\":\"c-wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void acceptsCtiEventsCdrPushAndCampaignCallback() throws Exception {
        List<ChituNativeCtiWsClient.CtiCallEvent> received = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(2);
        ChituNativeCtiWsClient.CtiEventListener listener = evt -> {
            if ("cti-wh-515".equals(evt.callId()) || "cti-wh-cdr".equals(evt.callId())) {
                received.add(evt);
                latch.countDown();
            }
        };
        nativeCtiWsClient.addCtiEventListener(listener);
        try {
            // 1. Standard 515 event via Authorization: Bearer
            mockMvc.perform(post("/api/v1/webhook/chitu/events")
                            .header("Authorization", "Bearer test-chitu-webhook-secret-999")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "messageId": 515,
                                      "tenantID": "10001",
                                      "thisDN": "10001_1002",
                                      "extension": "10001_1002",
                                      "otherDN": "19225890936",
                                      "callID": "cti-wh-515",
                                      "attachDatas": {
                                        "hangupCause": "UNALLOCATED_NUMBER",
                                        "fileName": "record/20261222/cti-wh-515.wav"
                                      }
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.dispatched").value(1));

            // 2. CDR-style push (no messageId) via query ?token=...
            mockMvc.perform(post("/api/v1/webhook/chitu/events")
                            .param("token", "test-chitu-webhook-secret-999")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "tenantId": "10001",
                                      "agent": "10001_1002",
                                      "extension": "1002",
                                      "dnis": "19225890936",
                                      "callId": "cti-wh-cdr",
                                      "filename": "record/20261222/cti-wh-cdr.wav",
                                      "hangupCause": "send_bye",
                                      "second": 42
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.dispatched").value(1));

            // 3. Outbound campaign state callback
            mockMvc.perform(post("/api/v1/webhook/chitu/events")
                            .header("X-Chitu-Token", "test-chitu-webhook-secret-999")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"tenantId":10000,"outboundId":70,"state":5,"stateText":"已结束"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.dispatched").value(1));

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(2);

            var e515 = received.stream().filter(e -> "cti-wh-515".equals(e.callId())).findFirst().orElseThrow();
            assertThat(e515.messageId()).isEqualTo(515);
            assertThat(e515.hangupCause()).isEqualTo("UNALLOCATED_NUMBER");
            assertThat(e515.fileName()).isEqualTo("record/20261222/cti-wh-515.wav");

            var eCdr = received.stream().filter(e -> "cti-wh-cdr".equals(e.callId())).findFirst().orElseThrow();
            assertThat(eCdr.messageId()).isEqualTo(515);
            assertThat(eCdr.agentDn()).isEqualTo("10001_1002");
            assertThat(eCdr.otherDn()).isEqualTo("19225890936");
            assertThat(eCdr.durationSec()).isEqualTo(42);
            assertThat(eCdr.fileName()).isEqualTo("record/20261222/cti-wh-cdr.wav");
        } finally {
            nativeCtiWsClient.removeCtiEventListener(listener);
        }
    }

    @Test
    void acceptsChituFreeswitchCdrCarryingCtiCallIdAndRecordFile() throws Exception {
        String ctiCallId = "7be3f0d1-9c42-4b1e-8f5a-2d6e9c3a1b20";
        String recordFile = "/opt/freeswitch/record/2026/12/22/" + ctiCallId + ".wav";
        List<ChituNativeCtiWsClient.CtiCallEvent> received = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        ChituNativeCtiWsClient.CtiEventListener listener = evt -> {
            if (ctiCallId.equals(evt.callId())) {
                received.add(evt);
                latch.countDown();
            }
        };
        nativeCtiWsClient.addCtiEventListener(listener);
        try {
            // The CDR Chitu 6.0.x pushes over HTTP spells nothing the way the WebSocket events do: the call is
            // ctiCallId, the recording recordFile, the peer number desinationNumber (Chitu's own spelling), the
            // call type ctiCallType and the length billsec. messageId is 0, i.e. no call event.
            postExpectingOneDispatch("""
                    {
                      "agent": "10001_1002",
                      "answerStamp": "2026-12-22 10:20:31",
                      "billsec": 35,
                      "callerIdNumber": "02588886666",
                      "campaignId": 0,
                      "channelAttr": "",
                      "channelData": "",
                      "contactData": "",
                      "context": "default",
                      "creationTime": "2026-12-22 10:21:06",
                      "ctiCallId": "7be3f0d1-9c42-4b1e-8f5a-2d6e9c3a1b20",
                      "ctiCallType": "2",
                      "desinationNumber": "13912345678",
                      "direction": "outbound",
                      "domainName": "10001",
                      "duration": 0,
                      "endStamp": "2026-12-22 10:21:06",
                      "enumeration": "",
                      "extension": "1002",
                      "extensionGroup": "",
                      "freeswitchIp": "192.168.1.10",
                      "hangupCause": "NORMAL_CLEARING",
                      "hangupDisposition": "send_bye",
                      "instanceData": "",
                      "ituCode": 16,
                      "ivrDtmfDigit": "",
                      "ivrId": "",
                      "messageId": 0,
                      "networkAddr": "192.168.1.20",
                      "originalAni": "1002",
                      "originalDnis": "913912345678",
                      "recordFile": "/opt/freeswitch/record/2026/12/22/7be3f0d1-9c42-4b1e-8f5a-2d6e9c3a1b20.wav",
                      "referenceID": 0,
                      "remoteMediaIp": "192.168.1.30",
                      "sipCode": 200,
                      "sipIp": "192.168.1.10",
                      "startStamp": "2026-12-22 10:20:26",
                      "tenantID": "10001",
                      "thisDN": "10001_1002",
                      "thisQueue": "",
                      "typeCode": "",
                      "typeText": "",
                      "uuid": "9f2c1b7e-3d4a-4e5f-a6b7-c8d9e0f1a2b3"
                    }
                    """);

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(1);

            var evt = received.get(0);
            assertThat(evt.messageId()).isEqualTo(515);
            assertThat(evt.callId()).isEqualTo(ctiCallId);
            assertThat(evt.fileName()).isEqualTo(recordFile);
            assertThat(evt.otherDn()).isEqualTo("13912345678");
            assertThat(evt.hangupCause()).isEqualTo("NORMAL_CLEARING");
            assertThat(evt.durationSec()).isEqualTo(35);
            assertThat(evt.callType()).isEqualTo(2);
            assertThat(evt.tenantId()).isEqualTo("10001");
            assertThat(evt.agentDn()).isEqualTo("10001_1002");
            assertThat(evt.extension()).isEqualTo("1002");
        } finally {
            nativeCtiWsClient.removeCtiEventListener(listener);
        }
    }

    @Test
    void acceptsChituCdrWithoutCallEventMessageId() throws Exception {
        Map<String, ChituNativeCtiWsClient.CtiCallEvent> received = new ConcurrentHashMap<>();
        CountDownLatch latch = new CountDownLatch(3);
        ChituNativeCtiWsClient.CtiEventListener listener = evt -> {
            if (evt.callId().startsWith("cti-cdr-alt-")) {
                received.put(evt.callId(), evt);
                latch.countDown();
            }
        };
        nativeCtiWsClient.addCtiEventListener(listener);
        try {
            // 1. No messageId at all, and only hangupDisposition tells the call has ended
            postExpectingOneDispatch("""
                    {
                      "ctiCallId": "cti-cdr-alt-no-message-id",
                      "desinationNumber": "13912345678",
                      "ctiCallType": 1,
                      "billsec": 12,
                      "hangupDisposition": "recv_bye"
                    }
                    """);

            // 2. messageId that is no call event: duration still wins over billsec, recording read from attachDatas
            postExpectingOneDispatch("""
                    {
                      "messageId": 15,
                      "ctiCallId": "cti-cdr-alt-message-id-15",
                      "thisDN": "10001_1002",
                      "otherDN": "13912345679",
                      "duration": 40,
                      "billsec": 35,
                      "attachDatas": {"recordFile": "record/20261222/cti-cdr-alt-message-id-15.wav"}
                    }
                    """);

            // 3. Call named by its uuid only, and only sipCode tells the call has ended
            postExpectingOneDispatch("""
                    {
                      "uuid": "cti-cdr-alt-uuid-only",
                      "originalDnis": "13912345680",
                      "sipCode": 480
                    }
                    """);

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(received).hasSize(3);
            assertThat(received.values()).allSatisfy(e -> assertThat(e.messageId()).isEqualTo(515));

            var noMessageId = received.get("cti-cdr-alt-no-message-id");
            assertThat(noMessageId.otherDn()).isEqualTo("13912345678");
            assertThat(noMessageId.callType()).isEqualTo(1);
            assertThat(noMessageId.durationSec()).isEqualTo(12);
            assertThat(noMessageId.fileName()).isEmpty();

            var nonEventMessageId = received.get("cti-cdr-alt-message-id-15");
            assertThat(nonEventMessageId.agentDn()).isEqualTo("10001_1002");
            assertThat(nonEventMessageId.otherDn()).isEqualTo("13912345679");
            assertThat(nonEventMessageId.durationSec()).isEqualTo(40);
            assertThat(nonEventMessageId.fileName()).isEqualTo("record/20261222/cti-cdr-alt-message-id-15.wav");

            var uuidOnly = received.get("cti-cdr-alt-uuid-only");
            assertThat(uuidOnly.otherDn()).isEqualTo("13912345680");
            assertThat(uuidOnly.hangupCause()).isEmpty();
        } finally {
            nativeCtiWsClient.removeCtiEventListener(listener);
        }
    }

    /** Posts {@code json} to the webhook and checks it came back OK with exactly one item dispatched. */
    private void postExpectingOneDispatch(String json) throws Exception {
        mockMvc.perform(post("/api/v1/webhook/chitu/events")
                        .header("Authorization", "Bearer test-chitu-webhook-secret-999")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dispatched").value(1));
    }
}
