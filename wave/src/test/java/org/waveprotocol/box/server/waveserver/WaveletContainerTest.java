/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.waveprotocol.box.server.waveserver;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.ByteString;

import junit.framework.TestCase;

import org.mockito.InOrder;
import org.waveprotocol.box.common.Receiver;
import org.waveprotocol.box.server.common.CoreWaveletOperationSerializer;
import org.waveprotocol.box.server.frontend.CommittedWaveletSnapshot;
import org.waveprotocol.box.server.persistence.PersistenceException;
import org.waveprotocol.box.server.persistence.memory.MemoryDeltaStore;
import org.waveprotocol.wave.federation.Proto.ProtocolHashedVersion;
import org.waveprotocol.wave.federation.Proto.ProtocolAppliedWaveletDelta;
import org.waveprotocol.wave.federation.Proto.ProtocolSignature;
import org.waveprotocol.wave.federation.Proto.ProtocolSignedDelta;
import org.waveprotocol.wave.federation.Proto.ProtocolWaveletDelta;
import org.waveprotocol.wave.model.conversation.Conversation;
import org.waveprotocol.wave.model.conversation.ConversationBlip;
import org.waveprotocol.wave.model.conversation.WaveBasedConversationView;
import org.waveprotocol.wave.model.conversation.WaveletBasedConversation;
import org.waveprotocol.wave.model.document.operation.DocOp;
import org.waveprotocol.wave.model.document.operation.impl.DocOpBuilder;
import org.waveprotocol.wave.model.id.IdGenerator;
import org.waveprotocol.wave.model.id.IdURIEncoderDecoder;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.operation.OperationException;
import org.waveprotocol.wave.model.operation.wave.AddParticipant;
import org.waveprotocol.wave.model.operation.wave.BlipContentOperation;
import org.waveprotocol.wave.model.operation.wave.RemoveParticipant;
import org.waveprotocol.wave.model.operation.wave.WaveletBlipOperation;
import org.waveprotocol.wave.model.operation.wave.WaveletDelta;
import org.waveprotocol.wave.model.operation.wave.WaveletOperation;
import org.waveprotocol.wave.model.operation.wave.WaveletOperationContext;
import org.waveprotocol.wave.model.schema.conversation.ConversationSchemas;
import org.waveprotocol.wave.model.version.HashedVersion;
import org.waveprotocol.wave.model.version.HashedVersionFactory;
import org.waveprotocol.wave.model.version.HashedVersionFactoryImpl;
import org.waveprotocol.wave.model.testing.FakeIdGenerator;
import org.waveprotocol.wave.model.testing.FakeSilentOperationSink;
import org.waveprotocol.wave.model.testing.FakeWaveView;
import org.waveprotocol.wave.model.wave.ParticipantId;
import org.waveprotocol.wave.model.wave.data.ObservableWaveletData;
import org.waveprotocol.wave.model.wave.data.ReadableWaveletData;
import org.waveprotocol.wave.util.escapers.jvm.JavaUrlCodec;
import org.waveprotocol.wave.model.operation.wave.TransformedWaveletDelta;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Tests for local and remote wavelet containers.
 *
 *
 */
public class WaveletContainerTest extends TestCase {

  private static final IdURIEncoderDecoder URI_CODEC =
      new IdURIEncoderDecoder(new JavaUrlCodec());
  private static final HashedVersionFactory HASH_FACTORY = new HashedVersionFactoryImpl(URI_CODEC);
  private static final Executor PERSIST_EXECUTOR = MoreExecutors.directExecutor();
  private static final Executor STORAGE_CONTINUATION_EXECUTOR = MoreExecutors.directExecutor();

  private static final String localDomain = "example.com";
  private static final WaveletName localWaveletName = WaveletName.of(
      WaveId.of(localDomain, "waveid"), WaveletId.of(localDomain, "waveletid"));
  private static final String remoteDomain = "example2.com";
  private static final WaveletName remoteWaveletName = WaveletName.of(
      WaveId.of(remoteDomain, "waveid"), WaveletId.of(remoteDomain, "waveletid"));
  private static final ParticipantId author = new ParticipantId("admin@" + localDomain);
  private static final Set<ParticipantId> participants = ImmutableSet.of(
      new ParticipantId("foo@" + localDomain), new ParticipantId("bar@example3.com"));
  private static final HashedVersion localVersion0 =
      HASH_FACTORY.createVersionZero(localWaveletName);
  private static final ByteString fakeSigner1 = ByteString.EMPTY;
  private static final ByteString fakeSigner2 = ByteString.copyFrom(new byte[] {1});
  private static final ProtocolSignature fakeSignature1 = ProtocolSignature.newBuilder()
      .setSignatureBytes(ByteString.EMPTY)
      .setSignerId(fakeSigner1)
      .setSignatureAlgorithm(ProtocolSignature.SignatureAlgorithm.SHA1_RSA)
      .build();
  private static final ProtocolSignature fakeSignature2 = ProtocolSignature.newBuilder()
      .setSignatureBytes(ByteString.copyFrom(new byte[] {1}))
      .setSignerId(fakeSigner2)
      .setSignatureAlgorithm(ProtocolSignature.SignatureAlgorithm.SHA1_RSA)
      .build();
  private static final WaveletOperationContext CONTEXT = new WaveletOperationContext(author,
      0, 1);

  private static final List<WaveletOperation> addParticipantOps = Lists.newArrayList();
  private static final List<WaveletOperation> removeParticipantOps = Lists.newArrayList();
  private static final List<WaveletOperation> doubleRemoveParticipantOps;

  static {
    for (ParticipantId p : participants) {
      addParticipantOps.add(new AddParticipant(CONTEXT, p));
      removeParticipantOps.add(new RemoveParticipant(CONTEXT, p));
    }

    Collections.reverse(removeParticipantOps);
    doubleRemoveParticipantOps = Lists.newArrayList(removeParticipantOps);
    doubleRemoveParticipantOps.addAll(removeParticipantOps);
  }

  private LocalWaveletContainerImpl localWavelet;
  private RemoteWaveletContainerImpl remoteWavelet;

  @Override
  public void setUp() throws Exception {
    super.setUp();
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    DeltaStore deltaStore = new MemoryDeltaStore();
    WaveletState localWaveletState =
        DeltaStoreBasedWaveletState.create(deltaStore.open(localWaveletName), PERSIST_EXECUTOR);
    localWavelet = new LocalWaveletContainerImpl(localWaveletName, notifiee,
        Futures.immediateFuture(localWaveletState), localDomain, STORAGE_CONTINUATION_EXECUTOR);
    localWavelet.awaitLoad();
    WaveletState remoteWaveletState =
        DeltaStoreBasedWaveletState.create(deltaStore.open(remoteWaveletName), PERSIST_EXECUTOR);
    remoteWavelet = new RemoteWaveletContainerImpl(remoteWaveletName, notifiee,
        Futures.immediateFuture(remoteWaveletState), STORAGE_CONTINUATION_EXECUTOR);
    remoteWavelet.awaitLoad();
  }

  // Tests

  public void testLocalApplyWaveletOperation() throws Exception {
    assertSuccessfulApplyWaveletOperations(localWavelet);
  }

  public void testRemoteApplyWaveletOperation() throws Exception {
    assertSuccessfulApplyWaveletOperations(remoteWavelet);
  }

  public void testLocalFailedWaveletOperations() throws Exception {
    assertFailedWaveletOperations(localWavelet);
  }

  public void testRemoteFailedWaveletOperations() throws Exception {
    assertFailedWaveletOperations(localWavelet);
  }

  public void testSuccessfulLocalRequest() throws Exception {
    ProtocolSignedDelta addDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature1)
        .setDelta(addParticipantProtoDelta(localWavelet).toByteString())
        .build();
    localWavelet.submitRequest(localWaveletName, addDelta);
    assertEquals(localWavelet.getCurrentVersion().getVersion(), 2);
    assertTrue(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner1));
    assertFalse(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner2));

    HashedVersion oldVersion = localWavelet.getCurrentVersion();
    ProtocolSignedDelta removeDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature2)
        .setDelta(ProtocolWaveletDelta.newBuilder(removeParticipantProtoDelta(localWavelet))
            .setHashedVersion(serialize(localWavelet.getCurrentVersion())).build().toByteString())
        .build();
    localWavelet.submitRequest(localWaveletName, removeDelta);
    assertEquals(localWavelet.getCurrentVersion().getVersion(), 4);
    assertTrue(localWavelet.isDeltaSigner(oldVersion, fakeSigner1));
    assertFalse(localWavelet.isDeltaSigner(oldVersion, fakeSigner2));
    assertTrue(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner2));
    assertFalse(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner1));
  }

  public void testFailedLocalWaveletRequest() throws Exception {
    ProtocolSignedDelta removeDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature1)
        .setDelta(removeParticipantProtoDelta(localWavelet).toByteString())
        .build();
    try {
      localWavelet.submitRequest(localWaveletName, removeDelta);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertEquals(localWavelet.getCurrentVersion(), localVersion0);

    ProtocolSignedDelta addDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature1)
        .setDelta(addParticipantProtoDelta(localWavelet).toByteString())
        .build();

    localWavelet.submitRequest(localWaveletName, addDelta);
    try {
      ProtocolSignedDelta addAgainDelta = ProtocolSignedDelta.newBuilder()
          .addSignature(fakeSignature2)
          .setDelta(ProtocolWaveletDelta.newBuilder(addParticipantProtoDelta(localWavelet))
              .setHashedVersion(serialize(localWavelet.getCurrentVersion()))
              .build().toByteString())
          .build();
      localWavelet.submitRequest(localWaveletName, addAgainDelta);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertEquals(localWavelet.getCurrentVersion().getVersion(), 2);
    assertTrue(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner1));
    assertFalse(localWavelet.isDeltaSigner(
        localWavelet.getCurrentVersion(), fakeSigner2));

    HashedVersion oldVersion = localWavelet.getCurrentVersion();
    ProtocolSignedDelta rollbackDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature1)
        .setDelta(ProtocolWaveletDelta.newBuilder(doubleRemoveParticipantProtoDelta(localWavelet))
            .setHashedVersion(serialize(localWavelet.getCurrentVersion()))
            .build().toByteString())
        .build();
    try {
      localWavelet.submitRequest(localWaveletName, rollbackDelta);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertEquals(localWavelet.getCurrentVersion(), oldVersion);
  }

  public void testDuplicateReplyDeltaRemainsIdempotentAfterLaterReplyEdit() throws Exception {
    WaveletName conversationalWaveletName = WaveletName.of(
        WaveId.of(localDomain, "w+replyDepth"), WaveletId.of(localDomain, "conv+root"));
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    DeltaStore deltaStore = new MemoryDeltaStore();
    WaveletState conversationalState =
        DeltaStoreBasedWaveletState.create(deltaStore.open(conversationalWaveletName), PERSIST_EXECUTOR);
    LocalWaveletContainerImpl conversationalWavelet = new LocalWaveletContainerImpl(
        conversationalWaveletName, notifiee, Futures.immediateFuture(conversationalState),
        localDomain, STORAGE_CONTINUATION_EXECUTOR, 5);
    conversationalWavelet.awaitLoad();

    FakeSilentOperationSink<WaveletOperation> sink = new FakeSilentOperationSink<WaveletOperation>();
    IdGenerator idGenerator = FakeIdGenerator.create();
    FakeWaveView waveView = FakeWaveView.builder(new ConversationSchemas())
        .with(idGenerator)
        .with(sink)
        .build();
    WaveBasedConversationView conversationView = WaveBasedConversationView.create(waveView, idGenerator);
    WaveletBasedConversation conversation = conversationView.createConversation();
    Conversation publicConversation = conversation;

    submitOps(conversationalWaveletName, conversationalWavelet, sink.getOps(), fakeConversationAuthor);
    sink.clear();

    ConversationBlip root = publicConversation.getRootThread().appendBlip();
    submitOps(conversationalWaveletName, conversationalWavelet, sink.getOps(), fakeConversationAuthor);
    sink.clear();

    ConversationBlip depthFourBlip = root;
    for (int depth = 1; depth <= 4; depth++) {
      depthFourBlip = depthFourBlip.addReplyThread().appendBlip();
      submitOps(conversationalWaveletName, conversationalWavelet, sink.getOps(),
          fakeConversationAuthor);
      sink.clear();
    }

    depthFourBlip.addReplyThread().appendBlip();
    ProtocolSignedDelta duplicateReplyDelta =
        createProtocolSignedDelta(new ArrayList<WaveletOperation>(sink.getOps()),
            conversationalWavelet.getCurrentVersion(), fakeConversationAuthor, fakeSignature1);
    WaveletDeltaRecord firstReplyRecord =
        conversationalWavelet.submitRequest(conversationalWaveletName, duplicateReplyDelta);
    HashedVersion versionAfterFirstReply = conversationalWavelet.getCurrentVersion();
    sink.clear();

    depthFourBlip.addReplyThread().appendBlip();
    submitOps(conversationalWaveletName, conversationalWavelet, sink.getOps(), fakeConversationAuthor);
    HashedVersion versionAfterLaterReply = conversationalWavelet.getCurrentVersion();
    sink.clear();

    WaveletDeltaRecord duplicateReplyRecord =
        conversationalWavelet.submitRequest(conversationalWaveletName, duplicateReplyDelta);

    assertEquals(versionAfterLaterReply.getVersion(),
        conversationalWavelet.getCurrentVersion().getVersion());
    assertEquals(firstReplyRecord.getResultingVersion(), duplicateReplyRecord.getResultingVersion());
  }

  public void testLoadStateDescriptionReflectsPendingAndCompletedLoad() throws Exception {
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    SettableFuture<WaveletState> pendingState = SettableFuture.create();
    TestWaveletContainer container =
        new TestWaveletContainer(localWaveletName, notifiee, pendingState);

    assertFalse(container.isLoaded());
    assertTrue(container.describeLoadState().contains("state=LOADING"));

    DeltaStore deltaStore = new MemoryDeltaStore();
    WaveletState loadedState =
        DeltaStoreBasedWaveletState.create(deltaStore.open(localWaveletName), PERSIST_EXECUTOR);
    pendingState.set(loadedState);

    container.awaitLoad();

    assertTrue(container.isLoaded());
    assertTrue(container.describeLoadState().contains("state=OK"));
  }

  public void testLoadReleasesWaiterWhileCommitExecutorIsBusy() throws Exception {
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    SettableFuture<WaveletState> pending = SettableFuture.create();
    ArrayDeque<Runnable> commits = new ArrayDeque<>();
    TestWaveletContainer container =
        new TestWaveletContainer(localWaveletName, notifiee, pending, commits::add);
    WaveletState state = mock(WaveletState.class);
    when(state.getWaveletName()).thenReturn(localWaveletName);
    when(state.persist(localVersion0)).thenReturn(Futures.immediateFuture(null));

    assertLoadReleasesWaiter(container, () -> pending.set(state));
    assertTrue(container.isLoaded());
    assertTrue(commits.isEmpty());

    ImmutableSet<String> domains = ImmutableSet.of(localDomain);
    container.triggerPersist(localVersion0, domains);
    verify(state, never()).flush(localVersion0);
    verify(notifiee, never()).waveletCommitted(localWaveletName, localVersion0, domains);
    assertEquals(1, commits.size());
    commits.remove().run();
    InOrder order = inOrder(state, notifiee);
    order.verify(state).flush(localVersion0);
    order.verify(notifiee).waveletCommitted(localWaveletName, localVersion0, domains);
  }

  public void testFailedLoadReleasesWaiterWhileCommitExecutorIsBusy() throws Exception {
    SettableFuture<WaveletState> pending = SettableFuture.create();
    ArrayDeque<Runnable> commits = new ArrayDeque<>();
    TestWaveletContainer container = new TestWaveletContainer(localWaveletName,
        mock(WaveletNotificationSubscriber.class), pending, commits::add);

    assertLoadReleasesWaiter(container,
        () -> pending.setException(new PersistenceException("load failed")));
    assertFalse(container.isLoaded());
    assertTrue(container.describeLoadState().contains("state=CORRUPTED"));
    assertTrue(commits.isEmpty());
  }

  private void assertLoadReleasesWaiter(TestWaveletContainer container, Runnable complete)
      throws Exception {
    // A commit callback may be waiting here, so the continuation queue cannot drain.
    FutureTask<Void> waiter = new FutureTask<>(() -> {
      container.awaitLoad();
      return null;
    });
    new Thread(waiter, "wavelet-load-waiter").start();
    try {
      complete.run();
      waiter.get(2, TimeUnit.SECONDS);
    } finally {
      waiter.cancel(true);
    }
  }

  public void testWaveletContainerDefaultsAreConservative() {
    WaveletContainer container = new ConservativeDefaultWaveletContainer();

    assertFalse(container.isLoaded());
    assertEquals("state=UNKNOWN, loaded=false", container.describeLoadState());
  }

  public void testAwaitLoadTimeoutMessageIncludesWaveletDiagnostics() throws Exception {
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    SettableFuture<WaveletState> pendingState = SettableFuture.create();
    TestWaveletContainer container =
        new TestWaveletContainer(localWaveletName, notifiee, pendingState);

    String message = container.formatAwaitLoadTimeoutMessage();

    assertTrue(message.contains(localWaveletName.toString()));
    assertTrue(message.contains("state=LOADING"));
  }

  public void testLocalEmptyDelta() throws Exception {
    ProtocolSignedDelta emptyDelta = ProtocolSignedDelta.newBuilder()
        .addSignature(fakeSignature1)
        .setDelta(ProtocolWaveletDelta.newBuilder()
            .setAuthor(author.toString())
            .setHashedVersion(serialize(localVersion0))
            .build().toByteString())
        .build();
    try {
      localWavelet.submitRequest(localWaveletName, emptyDelta);
      fail("Should fail");
    } catch (IllegalArgumentException e) {
      // Correct
    }
  }

  public void testOperationsOfDifferentSizes() throws Exception {
    String docId = "b+somedoc";
    DocOp docOp1 = new DocOpBuilder().characters("hi").build();
    WaveletDelta delta1 = createDelta(docId, docOp1, localVersion0);

    WaveServerTestUtil.applyDeltaToWavelet(localWavelet, delta1, 0L);
    try {
      DocOp docOp2 = new DocOpBuilder().characters("bye").build();
      WaveletDelta delta2 = createDelta(docId, docOp2, localWavelet.getCurrentVersion());

      WaveServerTestUtil.applyDeltaToWavelet(localWavelet, delta2, 0L);
      fail("Composition of \"hi\" and \"bye\" did not throw OperationException");
    } catch (OperationException expected) {
      // Correct
    }
  }

  public void testFailedPersistDoesNotFlushOrNotifyCommit() throws Exception {
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    WaveletState failingState = mock(WaveletState.class);
    when(failingState.getWaveletName()).thenReturn(localWaveletName);
    when(failingState.persist(localVersion0)).thenReturn(
        Futures.<Void>immediateFailedFuture(new PersistenceException("boom")));

    TestWaveletContainer container =
        new TestWaveletContainer(localWaveletName, notifiee, failingState);
    container.awaitLoad();

    container.triggerPersist(localVersion0, ImmutableSet.of(localDomain));

    verify(failingState, never()).flush(localVersion0);
    verify(notifiee, never()).waveletCommitted(
        localWaveletName, localVersion0, ImmutableSet.of(localDomain));
  }

  public void testInterruptedPersistListenerStillFlushesAndNotifiesCommit() throws Exception {
    WaveletNotificationSubscriber notifiee = mock(WaveletNotificationSubscriber.class);
    WaveletState successfulState = mock(WaveletState.class);
    when(successfulState.getWaveletName()).thenReturn(localWaveletName);
    when(successfulState.persist(localVersion0)).thenReturn(Futures.<Void>immediateFuture(null));

    TestWaveletContainer container =
        new TestWaveletContainer(localWaveletName, notifiee, successfulState);
    container.awaitLoad();

    boolean interruptedAfterListener = false;
    try {
      Thread.currentThread().interrupt();
      container.triggerPersist(localVersion0, ImmutableSet.of(localDomain));
      interruptedAfterListener = Thread.interrupted();
    } finally {
      Thread.interrupted();
    }

    verify(successfulState).flush(localVersion0);
    verify(notifiee).waveletCommitted(
        localWaveletName, localVersion0, ImmutableSet.of(localDomain));
    assertFalse(interruptedAfterListener);
  }

  // Utilities

  /**
   * Returns a {@link WaveletDelta} for the list of operations performed by
   * the author set in the constants.
   */
  private WaveletDelta createDelta(String docId, DocOp docOp, HashedVersion version) {
    return new WaveletDelta(author, version, Arrays.asList(new WaveletBlipOperation(
        docId, new BlipContentOperation(CONTEXT, docOp))));
  }

  /**
   * Check that a container succeeds when adding non-existent participants and removing existing
   * participants.
   */
  private void assertSuccessfulApplyWaveletOperations(WaveletContainerImpl with) throws Exception {
    WaveServerTestUtil.applyDeltaToWavelet(with, addParticipantDelta(with), 0L);
    assertEquals(with.accessSnapshot().getParticipants(), participants);

    WaveServerTestUtil.applyDeltaToWavelet(with, removeParticipantDelta(with), 0L);
    assertEquals(with.accessSnapshot().getParticipants(), Collections.emptySet());
  }

  /**
   * Check that a container fails when removing non-existent participants and adding duplicate
   * participants, and that the partipant list is preserved correctly.
   */
  private void assertFailedWaveletOperations(WaveletContainerImpl with) throws Exception {
    try {
      WaveServerTestUtil.applyDeltaToWavelet(with, removeParticipantDelta(with), 0L);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertNull(localWavelet.accessSnapshot());

    WaveServerTestUtil.applyDeltaToWavelet(with, addParticipantDelta(with), 0L);
    try {
      WaveServerTestUtil.applyDeltaToWavelet(with, addParticipantDelta(with), 0L);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertEquals(with.accessSnapshot().getParticipants(), participants);

    try {
      WaveServerTestUtil.applyDeltaToWavelet(with, doubleRemoveParticipantDelta(with), 0L);
      fail("Should fail");
    } catch (OperationException e) {
      // Correct
    }
    assertEquals(with.accessSnapshot().getParticipants(), participants);
  }

  private static WaveletDelta addParticipantDelta(WaveletContainerImpl target) {
    return new WaveletDelta(author, target.getCurrentVersion(), addParticipantOps);
  }

  private static ProtocolWaveletDelta addParticipantProtoDelta(WaveletContainerImpl target) {
    return serialize(addParticipantDelta(target));
  }

  private static WaveletDelta removeParticipantDelta(WaveletContainerImpl target) {
    return new WaveletDelta(author, target.getCurrentVersion(), removeParticipantOps);
  }

  private static ProtocolWaveletDelta removeParticipantProtoDelta(WaveletContainerImpl target) {
    return serialize(removeParticipantDelta(target));
  }

  private static WaveletDelta doubleRemoveParticipantDelta(WaveletContainerImpl target) {
    return new WaveletDelta(author, target.getCurrentVersion(),
        doubleRemoveParticipantOps);
  }

  private static ProtocolWaveletDelta doubleRemoveParticipantProtoDelta(
      WaveletContainerImpl target) {
    return serialize(doubleRemoveParticipantDelta(target));
  }

  private static ProtocolHashedVersion serialize(HashedVersion v) {
    return CoreWaveletOperationSerializer.serialize(v);
  }

  private static ProtocolWaveletDelta serialize(WaveletDelta d) {
    return CoreWaveletOperationSerializer.serialize(d);
  }

  private static ProtocolSignedDelta createProtocolSignedDelta(Iterable<WaveletOperation> ops,
      HashedVersion targetVersion, ParticipantId deltaAuthor, ProtocolSignature signature) {
    return ProtocolSignedDelta.newBuilder()
        .setDelta(CoreWaveletOperationSerializer.serialize(
            new WaveletDelta(deltaAuthor, targetVersion, ops)).toByteString())
        .addSignature(signature)
        .build();
  }

  private static void submitOps(WaveletName waveletName, LocalWaveletContainerImpl target,
      Iterable<WaveletOperation> operations, ParticipantId deltaAuthor) throws Exception {
    ArrayList<WaveletOperation> ops = new ArrayList<WaveletOperation>();
    for (WaveletOperation operation : operations) {
      ops.add(operation);
    }
    if (ops.isEmpty()) {
      return;
    }
    target.submitRequest(
        waveletName,
        createProtocolSignedDelta(ops, target.getCurrentVersion(), deltaAuthor, fakeSignature1));
  }

  private static final ParticipantId fakeConversationAuthor =
      new ParticipantId("fake@example.com");

  private static final class ConservativeDefaultWaveletContainer implements WaveletContainer {
    @Override
    public WaveletName getWaveletName() {
      return localWaveletName;
    }

    @Override
    public ObservableWaveletData copyWaveletData() {
      throw new UnsupportedOperationException();
    }

    @Override
    public CommittedWaveletSnapshot getSnapshot() {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T applyFunction(com.google.common.base.Function<ReadableWaveletData, T> function) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void requestHistory(HashedVersion versionStart, HashedVersion versionEnd,
        Receiver<ByteStringMessage<ProtocolAppliedWaveletDelta>> receiver) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void requestTransformedHistory(HashedVersion versionStart, HashedVersion versionEnd,
        Receiver<TransformedWaveletDelta> receiver) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean checkAccessPermission(ParticipantId participantId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public HashedVersion getLastCommittedVersion() {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean hasParticipant(ParticipantId participant) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ParticipantId getCreator() {
      throw new UnsupportedOperationException();
    }

    @Override
    public ParticipantId getSharedDomainParticipant() {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isEmpty() {
      throw new UnsupportedOperationException();
    }

    @Override
    public HashedVersion getHashedVersion(long version) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class TestWaveletContainer extends WaveletContainerImpl {
    TestWaveletContainer(WaveletName waveletName, WaveletNotificationSubscriber notifiee,
        WaveletState waveletState) {
      super(waveletName, notifiee, Futures.immediateFuture(waveletState), localDomain,
          STORAGE_CONTINUATION_EXECUTOR);
    }

    TestWaveletContainer(WaveletName waveletName, WaveletNotificationSubscriber notifiee,
        SettableFuture<WaveletState> waveletStateFuture) {
      this(waveletName, notifiee, waveletStateFuture, STORAGE_CONTINUATION_EXECUTOR);
    }

    TestWaveletContainer(WaveletName waveletName, WaveletNotificationSubscriber notifiee,
        SettableFuture<WaveletState> waveletStateFuture, Executor continuationExecutor) {
      super(waveletName, notifiee, waveletStateFuture, localDomain, continuationExecutor);
    }

    void triggerPersist(HashedVersion version, ImmutableSet<String> domainsToNotify) {
      acquireWriteLock();
      try {
        persist(version, domainsToNotify);
      } finally {
        releaseWriteLock();
      }
    }
  }
}
