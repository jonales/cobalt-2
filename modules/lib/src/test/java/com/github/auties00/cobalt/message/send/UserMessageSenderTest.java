package com.github.auties00.cobalt.message.send;
import com.github.auties00.cobalt.migration.LiveLidMigrationService;

import com.github.auties00.cobalt.client.linked.TestWhatsAppClient;
import com.github.auties00.cobalt.device.StubDeviceService;
import com.github.auties00.cobalt.exception.linked.WhatsAppMessageException;
import com.github.auties00.cobalt.message.MessageFixtures;
import com.github.auties00.cobalt.message.TestSignalSession;
import com.github.auties00.cobalt.message.send.crypto.MessageEncryption;
import com.github.auties00.cobalt.message.send.stanza.BizStanza;
import com.github.auties00.cobalt.message.send.stanza.BotStanza;
import com.github.auties00.cobalt.message.send.stanza.CtwaAttributionStanza;
import com.github.auties00.cobalt.message.send.stanza.MetaStanza;
import com.github.auties00.cobalt.message.send.stanza.ReportingStanza;
import com.github.auties00.cobalt.message.send.stanza.TcTokenStanza;
import com.github.auties00.cobalt.message.send.bot.BotProtobufTransform;
import com.github.auties00.cobalt.wire.linked.chat.ChatMessageInfo;
import com.github.auties00.cobalt.wire.linked.chat.ChatMessageInfoBuilder;
import com.github.auties00.cobalt.wire.core.jid.Jid;
import com.github.auties00.cobalt.wire.linked.message.LinkedMessageContainer;
import com.github.auties00.cobalt.wire.core.message.MessageKeyBuilder;
import com.github.auties00.cobalt.stanza.model.Stanza;
import com.github.auties00.cobalt.privacy.LiveTrustedContactTokenService;
import com.github.auties00.cobalt.stanza.model.StanzaBuilder;
import com.github.auties00.cobalt.props.TestABPropsService;
import com.github.auties00.cobalt.store.linked.LinkedWhatsAppStore;
import com.github.auties00.cobalt.wam.LiveWamService;
import com.github.auties00.cobalt.message.crypto.SignalCryptoLocks;
import com.github.auties00.libsignal.SignalSessionCipher;
import com.github.auties00.libsignal.groups.SignalGroupCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the {@link UserMessageSender} wire-stanza shape across a stubbed
 * multi-device fanout. The load-bearing cell is the 479 invariant: when the
 * chat is LID-addressed, every {@code <to jid="...">} under
 * {@code <participants>} must carry an LID-form recipient, since a PN entry
 * would trip the server's 479 recipient-addressing-mismatch nack. The sender
 * runs against a captured {@link TestWhatsAppClient} with separate per-device
 * recipient stores approximating the production one-store-per-device identity.
 */
@DisplayName("UserMessageSender")
class UserMessageSenderTest {

    private static final Jid SELF_PN = Jid.of("12025550100@s.whatsapp.net");
    private static final Jid SELF_LID = Jid.of("258252122116273@lid");
    private static final Jid PEER_LID = Jid.of("83116928594056@lid");
    private static final Jid PEER_DEVICE_PRIMARY = Jid.of("83116928594056:0@lid");
    private static final Jid PEER_DEVICE_COMPANION = Jid.of("83116928594056:1@lid");

    @Test
    @DisplayName("send: 1:1 LID fanout produces <message to=lid> with <participants> wrapping per-device <enc> nodes")
    void lidFanoutShape() {
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        // Two separate recipient stores so each device has its own identity.
        // In real life it's one store per device but we approximate here.
        var recipientPrimary = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipientCompanion = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY, recipientPrimary);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_COMPANION, recipientCompanion);

        var captured = new AtomicReference<Stanza>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create()
                        .withUserFanout(chat -> List.of(PEER_DEVICE_PRIMARY, PEER_DEVICE_COMPANION))
                        .withEnsureSessions(devices -> 0));

        var info = chatMessage("3EB0USR0001", PEER_LID, LinkedMessageContainer.of("hi"));
        sender.send(PEER_LID, info);

        var stanza = captured.get();
        assertNotNull(stanza, "exactly one <message> must be sent");
        assertEquals("message", stanza.description());
        assertEquals("3EB0USR0001", stanza.getAttributeAsString("id").orElseThrow());
        assertEquals(PEER_LID.toString(), stanza.getAttributeAsString("to").orElseThrow(),
                "outer to must be the chat JID (LID-form)");

        // Multi-device fanout wraps every <enc> under <participants>.
        var participants = stanza.getChild("participants").orElseThrow(
                () -> new AssertionError("multi-device fanout must wrap in <participants>"));
        var participantTos = participants.streamChildren("to").toList();
        assertEquals(2, participantTos.size(),
                "exactly one <to jid=...> per fanout device");
        for (var to : participantTos) {
            var enc = to.getChild("enc").orElseThrow();
            assertEquals("2", enc.getAttributeAsString("v").orElseThrow());
            assertEquals("pkmsg", enc.getAttributeAsString("type").orElseThrow(),
                    "first send to a session yields PKMSG");
        }
    }

    @Test
    @DisplayName("479 invariant: every participant <to jid=...> carries @lid when chat is @lid")
    void participantsAreLidWhenChatIsLid() {
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipientPrimary = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipientCompanion = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY, recipientPrimary);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_COMPANION, recipientCompanion);

        var captured = new AtomicReference<Stanza>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create()
                        .withUserFanout(chat -> List.of(PEER_DEVICE_PRIMARY, PEER_DEVICE_COMPANION)));

        sender.send(PEER_LID, chatMessage("3EB0479001", PEER_LID, LinkedMessageContainer.of("479 guard")));

        var stanza = captured.get();
        var participants = stanza.getChild("participants").orElseThrow();
        for (var to : participants.streamChildren("to").toList()) {
            var jid = to.getAttributeAsString("jid").orElseThrow();
            assertTrue(jid.endsWith("@lid"),
                    "479 invariant: every participant <to jid=...> must be @lid for an @lid chat, got " + jid);
            assertFalse(jid.endsWith("@s.whatsapp.net"),
                    "479 invariant: NO participant may be @s.whatsapp.net when outer is @lid: " + jid);
        }
    }

    @Test
    @DisplayName("send: <device-identity> sibling is emitted when any payload is PKMSG")
    void identityNodeOnPkmsg() {
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipientPrimary = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY, recipientPrimary);

        var captured = new AtomicReference<Stanza>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create().withUserFanout(chat -> List.of(PEER_DEVICE_PRIMARY)));

        sender.send(PEER_LID, chatMessage("3EB0IDENT01", PEER_LID, LinkedMessageContainer.of("hi")));

        var stanza = captured.get();
        assertTrue(stanza.getChild("device-identity").isPresent(),
                "PKMSG fanout must carry <device-identity> for recipient identity-key verification");
    }

    @Test
    @DisplayName("send: deviceService.ensureSessions is invoked with the fanout devices")
    void ensureSessionsReceivesFanout() {
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipientPrimary = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY, recipientPrimary);

        var ensureCalls = new ArrayList<Collection<Jid>>();
        var client = clientWithCapture(senderStore, new AtomicReference<>());
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create()
                        .withUserFanout(chat -> List.of(PEER_DEVICE_PRIMARY))
                        .withEnsureSessions(devices -> {
                            ensureCalls.add(devices);
                            return 0;
                        }));

        sender.send(PEER_LID, chatMessage("3EB0ENS001", PEER_LID, LinkedMessageContainer.of("hi")));

        assertEquals(1, ensureCalls.size(), "ensureSessions must be called exactly once per send");
        assertTrue(ensureCalls.getFirst().contains(PEER_DEVICE_PRIMARY),
                "ensureSessions must receive the fanout device list");
    }

    @Test
    @DisplayName("retry: a PN chat message is re-encrypted only for the LID device that asked, without fanout")
    void retryResendGoesOnlyToTheRequestingDevice() {
        var peerPn = Jid.of("5561924960401@s.whatsapp.net");
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        var recipient = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY, recipient);

        var captured = new AtomicReference<Stanza>();
        var ensureCalls = new ArrayList<Collection<Jid>>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create()
                        .withUserFanout(chat -> {
                            throw new AssertionError("a retry must not resolve the chat fanout");
                        })
                        .withEnsureSessions(devices -> {
                            ensureCalls.add(devices);
                            return 0;
                        }));

        var info = chatMessage("3EB0RETRY01", peerPn, LinkedMessageContainer.of("primeira"));
        var ack = sender.resendToDevice(PEER_DEVICE_PRIMARY, info, 1);

        assertTrue(ack.isSuccess());
        assertEquals(List.of(List.of(PEER_DEVICE_PRIMARY)), ensureCalls);
        var stanza = captured.get();
        assertEquals("3EB0RETRY01", stanza.getAttributeAsString("id").orElseThrow());
        assertEquals(PEER_DEVICE_PRIMARY.toString(), stanza.getAttributeAsString("to").orElseThrow(),
                "the copy goes to the device that asked for it");
        assertEquals("false", stanza.getAttributeAsString("device_fanout").orElseThrow());
        assertFalse(stanza.getChild("participants").isPresent(), "one device, no <participants>");
        var enc = stanza.getChild("enc").orElseThrow();
        assertEquals("1", enc.getAttributeAsString("count").orElseThrow());
        assertEquals("pkmsg", enc.getAttributeAsString("type").orElseThrow());
        assertTrue(stanza.getChild("device-identity").isPresent());
    }

    private static final Jid PEER_PN = Jid.of("5561924960401@s.whatsapp.net");
    private static final Jid SELF_PHONE_PN = Jid.of("12025550100:0@s.whatsapp.net");
    private static final Jid SELF_PHONE_LID = Jid.of("258252122116273:0@lid");

    // The server refuses the pre-keys of a migrated contact by phone number: PEER_PN has no session.
    private static LinkedWhatsAppStore storeWithMigratedPeer() {
        var senderStore = MessageFixtures.temporaryStore(SELF_PN, SELF_LID);
        TestSignalSession.establishSession(senderStore, SELF_PHONE_PN,
                MessageFixtures.temporaryStore(SELF_PN, SELF_LID));
        TestSignalSession.establishSession(senderStore, SELF_PHONE_LID,
                MessageFixtures.temporaryStore(SELF_PN, SELF_LID));
        TestSignalSession.establishSession(senderStore, PEER_DEVICE_PRIMARY,
                MessageFixtures.temporaryStore(SELF_PN, SELF_LID));
        return senderStore;
    }

    private static List<Jid> fanoutOf(Jid chat) {
        return chat.hasLidServer()
                ? List.of(PEER_DEVICE_PRIMARY, SELF_PHONE_LID)
                : List.of(PEER_PN, SELF_PHONE_PN);
    }

    @Test
    @DisplayName("migrated contact: without keys by phone number, the message goes out through the LID")
    void fallsBackToTheLidWhenThePhoneNumberHasNoKeys() {
        var senderStore = storeWithMigratedPeer();
        var captured = new AtomicReference<Stanza>();
        var sends = new AtomicInteger();
        var client = clientWithCapture(senderStore, captured, sends);
        var fanouts = new ArrayList<Jid>();
        var sender = userMessageSender(client, senderStore, StubDeviceService.create()
                .withUserFanout(chat -> {
                    fanouts.add(chat);
                    return fanoutOf(chat);
                })
                .withUserLid(pn -> Optional.of(PEER_LID)));

        sender.send(PEER_PN, chatMessage("3EB0LID0001", PEER_PN, LinkedMessageContainer.of("primeira")));

        assertEquals(List.of(PEER_PN, PEER_LID), fanouts);
        assertEquals(1, sends.get(), "nothing goes out before the recipient has a copy");
        var stanza = captured.get();
        assertEquals(PEER_LID.toString(), stanza.getAttributeAsString("to").orElseThrow());
        var recipients = stanza.getChild("participants").orElseThrow().streamChildren("to")
                .map(to -> to.getAttributeAsString("jid").orElseThrow())
                .toList();
        assertEquals(List.of(PEER_DEVICE_PRIMARY.toString(), SELF_PHONE_LID.toString()), recipients);
    }

    @Test
    @DisplayName("a message nobody but our own phone could read is refused, not sent")
    void refusesWhenNoRecipientDeviceGotACopy() {
        var senderStore = storeWithMigratedPeer();
        var captured = new AtomicReference<Stanza>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create().withUserFanout(UserMessageSenderTest::fanoutOf));
        var info = chatMessage("3EB0LID0003", PEER_PN, LinkedMessageContainer.of("perdida"));

        assertThrows(WhatsAppMessageException.Send.class, () -> sender.send(PEER_PN, info));
        assertNull(captured.get(), "no <message> may reach the socket");
    }

    @Test
    @DisplayName("message to self: the own devices are the recipients")
    void messageToSelfStillGoesOut() {
        var senderStore = storeWithMigratedPeer();
        var captured = new AtomicReference<Stanza>();
        var client = clientWithCapture(senderStore, captured);
        var sender = userMessageSender(client, senderStore,
                StubDeviceService.create().withUserFanout(chat -> List.of(SELF_PHONE_PN)));

        sender.send(SELF_PN, chatMessage("3EB0LID0004", SELF_PN, LinkedMessageContainer.of("nota")));

        assertTrue(captured.get().getChild("enc").isPresent());
    }

    private static TestWhatsAppClient clientWithCapture(LinkedWhatsAppStore store,
            AtomicReference<Stanza> capturedStanza, AtomicInteger sends) {
        return TestWhatsAppClient.create()
                .withStore(store)
                .withAbPropsService(TestABPropsService.builder().build())
                .withSendNodeHandler(nb -> {
                    sends.incrementAndGet();
                    capturedStanza.set(nb.build());
                    return new StanzaBuilder().description("ack").attribute("t", 1700000000L).build();
                });
    }

    // The returned ack carries only the t attribute, which AckParser reads as
    // a success result.
    private static TestWhatsAppClient clientWithCapture(LinkedWhatsAppStore store, AtomicReference<Stanza> capturedStanza) {
        return TestWhatsAppClient.create()
                .withStore(store)
                .withAbPropsService(TestABPropsService.builder().build())
                .withSendNodeHandler(nb -> {
                    capturedStanza.set(nb.build());
                    return new StanzaBuilder()
                            .description("ack")
                            .attribute("t", 1700000000L)
                            .build();
                });
    }

    private static UserMessageSender userMessageSender(TestWhatsAppClient client, LinkedWhatsAppStore store, StubDeviceService deviceService) {
        var ab = client.abPropsService();
        var encryption = new MessageEncryption(store,
                new SignalSessionCipher(store.signalStore()),
                new SignalGroupCipher(store.signalStore()),
                new SignalCryptoLocks());
        var wamService = new LiveWamService(client, ab);
        var lidMigrationService = new LiveLidMigrationService(client, ab, wamService);
        var bot = new BotStanza(encryption, new BotProtobufTransform(store));
        var biz = new BizStanza(store);
        var meta = new MetaStanza(store);
        var reporting = new ReportingStanza(ab);
        var ctwa = new CtwaAttributionStanza(store, ab);
        var tcToken = new TcTokenStanza(store, ab, new LiveTrustedContactTokenService(ab));
        return new UserMessageSender(client, encryption, deviceService, lidMigrationService, ab,
                bot, biz, meta, reporting, ctwa, tcToken, wamService);
    }

    private static ChatMessageInfo chatMessage(
            String id, Jid chatJid, LinkedMessageContainer container) {
        var key = new MessageKeyBuilder()
                .id(id)
                .parentJid(chatJid)
                .fromMe(true)
                .senderJid(SELF_LID)
                .build();
        return new ChatMessageInfoBuilder()
                .key(key)
                .senderJid(SELF_LID)
                .message(container)
                .messageSecret(new byte[32])
                .build();
    }
}
