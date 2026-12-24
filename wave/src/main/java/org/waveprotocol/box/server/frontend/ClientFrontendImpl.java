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

package org.waveprotocol.box.server.frontend;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.google.wave.api.SearchResult;

import org.waveprotocol.box.common.DeltaSequence;
import org.waveprotocol.box.common.comms.WaveClientRpc;
import org.waveprotocol.box.server.common.CoreWaveletOperationSerializer;
import org.waveprotocol.box.server.util.WaveletDataUtil;
import org.waveprotocol.box.server.waveserver.SearchProvider;
import org.waveprotocol.box.server.waveserver.WaveBus;
import org.waveprotocol.box.server.waveserver.WaveServerException;
import org.waveprotocol.box.server.waveserver.WaveletProvider;
import org.waveprotocol.box.server.waveserver.WaveletProvider.SubmitRequestListener;
import org.waveprotocol.box.server.waveserver.search.SearchWaveletSnapshotPublisher;
import org.waveprotocol.wave.federation.Proto.ProtocolWaveletDelta;
import org.waveprotocol.wave.model.id.IdFilter;
import org.waveprotocol.wave.model.id.IdUtil;
import org.waveprotocol.wave.model.id.InvalidIdException;
import org.waveprotocol.wave.model.id.ModernIdSerialiser;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.operation.wave.AddParticipant;
import org.waveprotocol.wave.model.operation.wave.RemoveParticipant;
import org.waveprotocol.wave.model.operation.wave.TransformedWaveletDelta;
import org.waveprotocol.wave.model.operation.wave.WaveletOperation;
import org.waveprotocol.wave.model.version.HashedVersion;
import org.waveprotocol.wave.model.wave.ParticipantId;
import org.waveprotocol.wave.model.wave.data.ReadableWaveletData;
import org.waveprotocol.wave.util.logging.Log;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.Nullable;


/**
 * Implements {@link ClientFrontend}.
 *
 * When a wavelet is added and it's not at version 0, buffer updates until a
 * request for the wavelet's history has completed.
 */
public class ClientFrontendImpl implements ClientFrontend, WaveBus.Subscriber {
  private static final Log LOG = Log.get(ClientFrontendImpl.class);

  private final static AtomicInteger channel_counter = new AtomicInteger(0);

  private final WaveletProvider waveletProvider;
  private final WaveletInfo waveletInfo;
  @Nullable private final SearchProvider searchProvider;
  @Nullable private final SearchWaveletSnapshotPublisher searchSnapshotPublisher;

  /**
   * Creates a client frontend and subscribes it to the wave bus.
   *
   * @throws WaveServerException if the server fails during initialization.
   */
  public static ClientFrontendImpl create(WaveletProvider waveletProvider, WaveBus wavebus,
      WaveletInfo waveletInfo) throws WaveServerException {
    return create(waveletProvider, wavebus, waveletInfo, null, null);
  }

  /**
   * Creates a client frontend with optional search bootstrap services and subscribes it to the
   * wave bus.
   */
  public static ClientFrontendImpl create(WaveletProvider waveletProvider, WaveBus wavebus,
      WaveletInfo waveletInfo, @Nullable SearchProvider searchProvider,
      @Nullable SearchWaveletSnapshotPublisher searchSnapshotPublisher)
      throws WaveServerException {

    ClientFrontendImpl impl =
        new ClientFrontendImpl(
            waveletProvider, waveletInfo, searchProvider, searchSnapshotPublisher);

    wavebus.subscribe(impl);
    return impl;
  }

  /**
   * Constructor.
   *
   * @param waveletProvider
   * @param waveDomain the server wave domain. It is assumed that the wave domain is valid.
   */
  @VisibleForTesting
  ClientFrontendImpl(
      WaveletProvider waveletProvider, WaveletInfo waveletInfo) {
    this(waveletProvider, waveletInfo, null, null);
  }

  @VisibleForTesting
  ClientFrontendImpl(
      WaveletProvider waveletProvider, WaveletInfo waveletInfo,
      @Nullable SearchProvider searchProvider,
      @Nullable SearchWaveletSnapshotPublisher searchSnapshotPublisher) {
    this.waveletProvider = waveletProvider;
    this.waveletInfo = waveletInfo;
    this.searchProvider = searchProvider;
    this.searchSnapshotPublisher = searchSnapshotPublisher;
  }

  @Override
  public void openRequest(ParticipantId loggedInUser, WaveId waveId, IdFilter waveletIdFilter,
      Collection<WaveClientRpc.WaveletVersion> knownWavelets, @Nullable String searchQuery,
      OpenListener openListener) {
    LOG.info("received openRequest from " + loggedInUser + " for " + waveId + ", filter "
        + waveletIdFilter + ", known wavelets: " + knownWavelets);

    // TODO(josephg): Make it possible for this to succeed & return public
    // waves.
    if (loggedInUser == null) {
      openListener.onFailure("Not logged in");
      return;
    }

    try {
      waveletInfo.initialiseWave(waveId);
    } catch (WaveServerException e) {
      LOG.severe("Wave server failed lookup for " + waveId, e);
      openListener.onFailure("Wave server failed to look up wave");
      return;
    }

    String channelId = generateChannelID();
    UserManager userManager = waveletInfo.getUserManager(loggedInUser);
    WaveViewSubscription subscription =
        userManager.subscribe(waveId, waveletIdFilter, channelId, openListener);
    LOG.info("Subscribed " + loggedInUser + " to " + waveId + " channel " + channelId);

    if (searchQuery != null && !searchQuery.isEmpty()
        && searchProvider != null && searchSnapshotPublisher != null) {
      if (!bootstrapSearchSubscription(
          loggedInUser, searchQuery, userManager, subscription, openListener)) {
        return;
      }
      WaveletName dummyWaveletName = createDummyWaveletName(waveId);
      LOG.fine("sending marker for " + dummyWaveletName);
      openListener.onUpdate(dummyWaveletName, null, DeltaSequence.empty(), null, true, null);
      return;
    }

    ListMultimap<WaveletId, HashedVersion> knownVersions = parseKnownWavelets(knownWavelets);
    Set<WaveletId> waveletIds;
    try {
      waveletIds = waveletInfo.visibleWaveletsFor(subscription, loggedInUser);
    } catch (WaveServerException e1) {
      waveletIds = Sets.newHashSet();
      LOG.warning("Failed to retrieve visible wavelets for " + loggedInUser, e1);
    }
    for (WaveletId waveletId : waveletIds) {
      WaveletName waveletName = WaveletName.of(waveId, waveletId);
      // Ensure that implicit participants will also receive updates.
      // TODO (Yuri Z.) If authorizing participant was removed from the wave
      // (the shared domain participant), then all implicit participant that
      // were authorized should be unsubsrcibed.
      waveletInfo.notifyAddedImplcitParticipant(waveletName, loggedInUser);
      // The WaveletName by which the waveletProvider knows the relevant deltas

      CommittedWaveletSnapshot snapshotToSend;

      // Send a snapshot of the current state, or only what follows the state that
      // the client already knows.
      try {
        snapshotToSend = waveletProvider.getSnapshot(waveletName);
      } catch (WaveServerException e) {
        LOG.warning("Failed to retrieve snapshot for wavelet " + waveletName, e);
        userManager.unsubscribe(subscription);
        openListener.onFailure("Wave server failure retrieving wavelet");
        return;
      }
      if (snapshotToSend == null && isMissingUserDataWavelet(waveletName, loggedInUser)) {
        snapshotToSend = createEmptyUserDataSnapshot(waveletName, loggedInUser);
      }

      LOG.fine("snapshot in response is: " + (snapshotToSend != null));
      List<TransformedWaveletDelta> missedDeltas = snapshotToSend == null ? null
          : deltasSinceKnownVersion(
              waveletName, snapshotToSend, knownVersions.get(waveletId), loggedInUser);
      if (missedDeltas != null) {
        // The client has this wavelet already, resume it.
        openListener.onUpdate(waveletName, null, missedDeltas, snapshotToSend.committedVersion,
            null, channelId);
      } else if (snapshotToSend == null) {
        // Signal channel establishment for a visible wavelet that has no snapshot yet.
        openListener.onUpdate(waveletName, snapshotToSend, DeltaSequence.empty(), null, null,
            channelId);
      } else {
        // Send the snapshot.
        openListener.onUpdate(waveletName, snapshotToSend, DeltaSequence.empty(),
            snapshotToSend.committedVersion, null, channelId);
      }
    }

    WaveletName dummyWaveletName = createDummyWaveletName(waveId);
    if (waveletIds.size() == 0) {
      // Send message with just the channel id.
      LOG.info("sending just a channel id for " + dummyWaveletName);
      openListener.onUpdate(dummyWaveletName, null, DeltaSequence.empty(), null, null, channelId);
    }
    LOG.fine("sending marker for " + dummyWaveletName);
    openListener.onUpdate(dummyWaveletName, null, DeltaSequence.empty(), null, true, null);
  }

  private static ListMultimap<WaveletId, HashedVersion> parseKnownWavelets(
      Collection<WaveClientRpc.WaveletVersion> knownWavelets) {
    ListMultimap<WaveletId, HashedVersion> versions = ArrayListMultimap.create();
    for (WaveClientRpc.WaveletVersion known : knownWavelets) {
      try {
        versions.put(ModernIdSerialiser.INSTANCE.deserialiseWaveletId(known.getWaveletId()),
            CoreWaveletOperationSerializer.deserialize(known.getHashedVersion()));
      } catch (InvalidIdException e) {
        LOG.warning("Ignoring known wavelet with an invalid id", e);
      }
    }
    return versions;
  }

  /**
   * Finds the deltas with which a client can resume a wavelet after a reconnect.
   *
   * @param snapshot current state of the wavelet
   * @param knownVersions versions from which the client can resume
   * @return an empty delta at the latest known version that is in the wavelet's
   *         history, followed by all deltas from that version up to the snapshot;
   *         or null if the client has to load the snapshot
   */
  @Nullable
  private List<TransformedWaveletDelta> deltasSinceKnownVersion(WaveletName waveletName,
      CommittedWaveletSnapshot snapshot, List<HashedVersion> knownVersions,
      ParticipantId loggedInUser) {
    HashedVersion current = snapshot.snapshot.getHashedVersion();
    List<HashedVersion> latestFirst = Lists.newArrayList(knownVersions);
    latestFirst.sort(Comparator.comparingLong(HashedVersion::getVersion).reversed());
    for (HashedVersion known : latestFirst) {
      if (known.getVersion() > current.getVersion()) {
        // The server has lost this version, e.g. it stopped before saving it.
        continue;
      }
      List<TransformedWaveletDelta> deltas = Lists.newArrayList();
      deltas.add(new TransformedWaveletDelta(loggedInUser, known,
          snapshot.snapshot.getLastModifiedTime(), Collections.<WaveletOperation>emptyList()));
      if (known.equals(current)) {
        return deltas;
      }
      try {
        waveletProvider.getHistory(waveletName, known, current, delta -> {
          deltas.add(delta);
          return true;
        });
        return deltas;
      } catch (WaveServerException e) {
        LOG.info("Can not resume " + waveletName + " from version " + known.getVersion() + ": "
            + e.getMessage());
      }
    }
    if (!knownVersions.isEmpty()) {
      LOG.warning("Client of " + loggedInUser + " can not resume " + waveletName
          + ", sending a snapshot");
    }
    return null;
  }

  private boolean bootstrapSearchSubscription(ParticipantId loggedInUser, String searchQuery,
      UserManager userManager, WaveViewSubscription subscription, OpenListener openListener) {
    try {
      if (!searchSnapshotPublisher.hasLiveSubscription(loggedInUser, searchQuery)) {
        throw new IllegalStateException(
            "Search subscription was not registered for query '" + searchQuery + "'");
      }
      SearchResult searchResult =
          searchProvider.search(
              loggedInUser,
              searchQuery,
              0,
              SearchWaveletSnapshotPublisher.LIVE_SEARCH_NUM_RESULTS);
      if (searchResult == null) {
        searchResult = new SearchResult(searchQuery);
        searchResult.setTotalResults(0);
      }
      searchSnapshotPublisher.publishBootstrap(loggedInUser, searchQuery, searchResult);
      return true;
    } catch (RuntimeException e) {
      LOG.warning("Failed to bootstrap OT search subscription for " + loggedInUser
          + " query '" + searchQuery + "'", e);
      userManager.unsubscribe(subscription);
      openListener.onFailure("Failed to bootstrap search subscription for query '" + searchQuery + "'");
      return false;
    }
  }

  private String generateChannelID() {
    return "ch" + channel_counter.addAndGet(1);
  }

  @Override
  public void submitRequest(ParticipantId loggedInUser, final WaveletName waveletName,
      final ProtocolWaveletDelta delta, final String channelId,
      final SubmitRequestListener listener) {
    final ParticipantId author = new ParticipantId(delta.getAuthor());

    if (!author.equals(loggedInUser)) {
      listener.onFailure("Author field on delta must match logged in user");
      return;
    }

    waveletInfo.getUserManager(author).submitRequest(channelId, waveletName);
    // The outstanding-submit bookkeeping above must be paired with exactly one
    // submitResponse, otherwise the channel's updates are held back forever.
    // Guard against both a missing response and a double response.
    final AtomicBoolean responded = new AtomicBoolean(false);
    try {
      waveletProvider.submitRequest(waveletName, delta, new SubmitRequestListener() {
        @Override
        public void onSuccess(int operationsApplied,
            HashedVersion hashedVersionAfterApplication, long applicationTimestamp) {
          if (responded.compareAndSet(false, true)) {
            listener.onSuccess(operationsApplied, hashedVersionAfterApplication,
                applicationTimestamp);
            waveletInfo.getUserManager(author).submitResponse(channelId, waveletName,
                hashedVersionAfterApplication);
          }
        }

        @Override
        public void onFailure(String error) {
          if (responded.compareAndSet(false, true)) {
            listener.onFailure(error);
            waveletInfo.getUserManager(author).submitResponse(channelId, waveletName, null);
          }
        }
      });
    } catch (RuntimeException e) {
      // The wavelet provider rejected the submit synchronously (e.g. a signing
      // or initialization failure) without invoking the listener. Release the
      // outstanding-submit bookkeeping and report the failure to the client.
      if (responded.compareAndSet(false, true)) {
        LOG.warning("Submit to " + waveletName + " failed synchronously", e);
        // Don't leak internal exception details to the client.
        listener.onFailure("Submit failed");
        waveletInfo.getUserManager(author).submitResponse(channelId, waveletName, null);
      } else {
        throw e;
      }
    }
  }

  @Override
  public void waveletCommitted(WaveletName waveletName, HashedVersion version) {
    for (ParticipantId participant : waveletInfo.getWaveletParticipants(waveletName)) {
      waveletInfo.getUserManager(participant).onCommit(waveletName, version);
    }
  }

  /**
   * Sends new deltas to a particular user on a particular wavelet.
   * Updates the participants of the specified wavelet if the participant was added or removed.
   *
   * @param waveletName the waveletName which the deltas belong to.
   * @param participant on the wavelet.
   * @param newDeltas newly arrived deltas of relevance for participant. Must
   *        not be empty.
   * @param add whether the participant is added by the first delta.
   * @param remove whether the participant is removed by the last delta.
   */
  private void participantUpdate(WaveletName waveletName, ParticipantId participant,
      DeltaSequence newDeltas, boolean add, boolean remove) {
    if(LOG.isFineLoggable()) {
      LOG.fine("Notifying " + participant + " for " + waveletName);
    }
    if (add) {
      waveletInfo.notifyAddedExplicitWaveletParticipant(waveletName, participant);
    }
    waveletInfo.getUserManager(participant).onUpdate(waveletName, newDeltas);
    if (remove) {
      waveletInfo.notifyRemovedExplicitWaveletParticipant(waveletName, participant);
    }
  }

  /**
   * Tracks wavelet versions and ensures that the deltas are contiguous. Updates
   * wavelet subscribers with new new deltas.
   */
  @Override
  public void waveletUpdate(ReadableWaveletData wavelet, DeltaSequence newDeltas) {
    if (newDeltas.isEmpty()) {
      return;
    }

    WaveletName waveletName = WaveletName.of(wavelet.getWaveId(), wavelet.getWaveletId());
    backfillWaveletState(waveletName, wavelet, newDeltas);

    waveletInfo.syncWaveletVersion(waveletName, newDeltas);

    Set<ParticipantId> remainingparticipants =
        Sets.newHashSet(waveletInfo.getWaveletParticipants(waveletName));
    // Participants added during the course of newDeltas.
    Set<ParticipantId> newParticipants = Sets.newHashSet();
    for (int i = 0; i < newDeltas.size(); i++) {
      TransformedWaveletDelta delta = newDeltas.get(i);
      // Participants added or removed in this delta get the whole delta.
      for (WaveletOperation op : delta) {
        if (op instanceof AddParticipant) {
          ParticipantId p = ((AddParticipant) op).getParticipantId();
          remainingparticipants.add(p);
          newParticipants.add(p);
        }
        if (op instanceof RemoveParticipant) {
          ParticipantId p = ((RemoveParticipant) op).getParticipantId();
          remainingparticipants.remove(p);
          participantUpdate(waveletName, p, newDeltas.subList(0, i + 1), newParticipants.remove(p),
              true);
        }
      }
    }

    // Send out deltas to those who end up being participants at the end
    // (either because they already were, or because they were added).
    for (ParticipantId p : remainingparticipants) {
      boolean isNew = newParticipants.contains(p);
      participantUpdate(waveletName, p, newDeltas, isNew, false);
    }
  }

  @VisibleForTesting
  static WaveletName createDummyWaveletName(WaveId waveId) {
    final WaveletName dummyWaveletName =
      WaveletName.of(waveId, WaveletId.of(waveId.getDomain(), "dummy+root"));
    return dummyWaveletName;
  }

  private boolean isMissingUserDataWavelet(WaveletName waveletName, ParticipantId loggedInUser) {
    return IdUtil.isUserDataWavelet(waveletName.waveletId)
        && waveletName.waveletId.equals(IdUtil.buildUserDataWaveletId(loggedInUser));
  }

  private CommittedWaveletSnapshot createEmptyUserDataSnapshot(WaveletName waveletName,
      ParticipantId loggedInUser) {
    HashedVersion version = waveletInfo.getCurrentWaveletVersion(waveletName);
    ReadableWaveletData snapshot = WaveletDataUtil.createEmptyWavelet(waveletName, loggedInUser,
        version, System.currentTimeMillis());
    return new CommittedWaveletSnapshot(snapshot, version);
  }

  private void backfillWaveletState(WaveletName waveletName, ReadableWaveletData wavelet,
      DeltaSequence newDeltas) {
    if (waveletInfo.getCurrentWaveletVersion(waveletName).getVersion() != 0
        || newDeltas.getStartVersion() == 0) {
      return;
    }

    Set<ParticipantId> participants = Sets.newHashSet(wavelet.getParticipants());
    for (int i = newDeltas.size() - 1; i >= 0; i--) {
      TransformedWaveletDelta delta = newDeltas.get(i);
      for (WaveletOperation operation : delta) {
        if (operation instanceof AddParticipant) {
          participants.remove(((AddParticipant) operation).getParticipantId());
        }
        if (operation instanceof RemoveParticipant) {
          participants.add(((RemoveParticipant) operation).getParticipantId());
        }
      }
    }

    waveletInfo.backfillWavelet(waveletName, HashedVersion.unsigned(newDeltas.getStartVersion()),
        participants);
  }
}
