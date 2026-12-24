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

package org.waveprotocol.box.webclient.client;

import org.waveprotocol.wave.model.util.Preconditions;

import org.waveprotocol.box.common.comms.DocumentSnapshot;
import org.waveprotocol.box.common.comms.ProtocolSubmitResponse;
import org.waveprotocol.box.common.comms.ProtocolWaveletUpdate;
import org.waveprotocol.box.common.comms.WaveletSnapshot;
import org.waveprotocol.box.common.comms.jso.ProtocolSubmitRequestJsoImpl;
import org.waveprotocol.box.common.comms.jso.ProtocolWaveletUpdateJsoImpl;
import org.waveprotocol.box.webclient.common.WaveletOperationSerializer;
import org.waveprotocol.wave.client.common.util.ClientPercentEncoderDecoder;
import org.waveprotocol.wave.client.events.ClientEvents;
import org.waveprotocol.wave.client.events.Log;
import org.waveprotocol.wave.client.events.NetworkStatusEvent;
import org.waveprotocol.wave.client.events.NetworkStatusEvent.ConnectionStatus;
import org.waveprotocol.wave.client.events.NetworkStatusEventHandler;
import org.waveprotocol.wave.concurrencycontrol.channel.WaveViewDisconnectTracker;
import org.waveprotocol.wave.concurrencycontrol.channel.WaveViewService;
import org.waveprotocol.wave.concurrencycontrol.common.ResponseCode;
import org.waveprotocol.wave.federation.ProtocolHashedVersion;
import org.waveprotocol.wave.federation.ProtocolWaveletDelta;
import org.waveprotocol.wave.federation.jso.ProtocolWaveletDeltaJsoImpl;
import org.waveprotocol.wave.model.document.operation.DocInitialization;
import org.waveprotocol.wave.model.document.operation.impl.DocOpUtil;
import org.waveprotocol.wave.model.id.IdFilter;
import org.waveprotocol.wave.model.id.IdURIEncoderDecoder;
import org.waveprotocol.wave.model.id.InvalidIdException;
import org.waveprotocol.wave.model.id.ModernIdSerialiser;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.operation.wave.TransformedWaveletDelta;
import org.waveprotocol.wave.model.operation.wave.WaveletDelta;
import org.waveprotocol.wave.model.operation.wave.WaveletOperation;
import org.waveprotocol.wave.model.util.CollectionUtils;
import org.waveprotocol.wave.model.version.HashedVersion;
import org.waveprotocol.wave.model.version.HashedVersionFactory;
import org.waveprotocol.wave.model.version.HashedVersionZeroFactoryImpl;
import org.waveprotocol.wave.model.wave.ParticipantId;
import org.waveprotocol.wave.model.wave.data.DocumentFactory;
import org.waveprotocol.wave.model.wave.data.ObservableWaveletData;
import org.waveprotocol.wave.model.wave.data.impl.WaveletDataImpl;

import com.google.gwt.event.shared.HandlerRegistration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.waveprotocol.box.stat.AsyncCallContext;

/**
 * Implements the {@link WaveViewService} using RPCs.
 */
public final class RemoteWaveViewService implements WaveViewService, WaveWebSocketCallback {

  private static final Log LOG = Log.get(RemoteWaveViewService.class);

  /**
   * Provides an update notification by lazily extracting and deserializing
   * components out of a serialized update message.
   */
  private class WaveViewServiceUpdateImpl implements WaveViewServiceUpdate {
    private final ProtocolWaveletUpdate update;

    // Cache expensive values
    private List<TransformedWaveletDelta> deltas;
    private ObservableWaveletData snapshot;

    WaveViewServiceUpdateImpl(ProtocolWaveletUpdate update) {
      this.update = update;
    }

    @Override
    public boolean hasChannelId() {
      return update.hasChannelId();
    }

    @Override
    public String getChannelId() {
      return update.getChannelId();
    }

    @Override
    public boolean hasCurrentVersion() {
      return update.hasResultingVersion();
    }

    @Override
    public HashedVersion getCurrentVersion() {
      return deserialize(update.getResultingVersion());
    }

    @Override
    public boolean hasDeltas() {
      return update.getAppliedDeltaSize() > 0;
    }

    @Override
    public List<TransformedWaveletDelta> getDeltaList() {
      return deltas == null //
          ? deltas = deserialize(update.getAppliedDelta(), update.getResultingVersion()) : deltas;
    }

    @Override
    public boolean hasLastCommittedVersion() {
      return update.hasCommitNotice();
    }

    @Override
    public HashedVersion getLastCommittedVersion() {
      return deserialize(update.getCommitNotice());
    }

    @Override
    public boolean hasWaveletId() {
      // The proto definition is incorrect, and is marked as a required field,
      // so there is no generated hasWaveletName().
      return update.getWaveletName() != null;
    }

    @Override
    public WaveletId getWaveletId() {
      return deserialize(update.getWaveletName()).waveletId;
    }

    @Override
    public boolean hasWaveletSnapshot() {
      return update.hasSnapshot();
    }

    @Override
    public ObservableWaveletData getWaveletSnapshot() {
      return snapshot == null ? snapshot = deserialize(waveId, update.getSnapshot()) : snapshot;
    }

    @Override
    public boolean hasMarker() {
      return update.hasMarker() && update.getMarker();
    }

    @Override
    public boolean hasFragments() { return update.hasFragments(); }

    @Override
    public org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload getFragments() {
      if (!update.hasFragments()) {
        return null;
      }
      org.waveprotocol.box.common.comms.ProtocolFragments f = update.getFragments();
      // Translate to client DTO used by ViewChannelImpl/appliers
      java.util.List<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Range> ranges =
          new java.util.ArrayList<>();
      java.util.List<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Fragment> fragments =
          new java.util.ArrayList<>();
      for (org.waveprotocol.box.common.comms.ProtocolFragmentRange r : f.getRange()) {
        String seg = r.getSegment();
        org.waveprotocol.wave.model.id.SegmentId sid = null;
        if ("index".equals(seg)) {
          sid = org.waveprotocol.wave.model.id.SegmentId.INDEX_ID;
        } else if ("manifest".equals(seg)) {
          sid = org.waveprotocol.wave.model.id.SegmentId.MANIFEST_ID;
        } else if (seg != null && seg.startsWith("blip:")) {
          sid = org.waveprotocol.wave.model.id.SegmentId.ofBlipId(seg.substring("blip:".length()));
        }
        if (sid != null) {
          ranges.add(new org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Range(
              sid, r.getFrom(), r.getTo()));
        }
      }
      for (int i = 0; i < f.getFragmentSize(); i++) {
        org.waveprotocol.box.common.comms.ProtocolFragment fragment = f.getFragment(i);
        String seg = fragment.getSegment();
        org.waveprotocol.wave.model.id.SegmentId sid = null;
        if ("index".equals(seg)) {
          sid = org.waveprotocol.wave.model.id.SegmentId.INDEX_ID;
        } else if ("manifest".equals(seg)) {
          sid = org.waveprotocol.wave.model.id.SegmentId.MANIFEST_ID;
        } else if (seg != null && seg.startsWith("blip:")) {
          sid = org.waveprotocol.wave.model.id.SegmentId.ofBlipId(seg.substring("blip:".length()));
        }
        if (sid == null) {
          continue;
        }
        java.util.List<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation> adjust =
            new java.util.ArrayList<>(fragment.getAdjustOperationSize());
        for (int j = 0; j < fragment.getAdjustOperationSize(); j++) {
          org.waveprotocol.box.common.comms.ProtocolFragmentOperation op = fragment.getAdjustOperation(j);
          adjust.add(new org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation(
              op.getOperations(), op.hasAuthor() ? op.getAuthor() : null, op.getTargetVersion(), op.getTimestamp()));
        }
        java.util.List<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation> diff =
            new java.util.ArrayList<>(fragment.getDiffOperationSize());
        for (int j = 0; j < fragment.getDiffOperationSize(); j++) {
          org.waveprotocol.box.common.comms.ProtocolFragmentOperation op = fragment.getDiffOperation(j);
          diff.add(new org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation(
              op.getOperations(), op.hasAuthor() ? op.getAuthor() : null, op.getTargetVersion(), op.getTimestamp()));
        }
        String rawSnapshot = fragment.hasSnapshot() ? fragment.getSnapshot().getRawSnapshot() : null;
        fragments.add(new org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Fragment(
            sid, rawSnapshot,
            adjust.isEmpty() ? java.util.Collections.<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation>emptyList() : adjust,
            diff.isEmpty() ? java.util.Collections.<org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.Operation>emptyList() : diff));
      }
      return org.waveprotocol.wave.concurrencycontrol.channel.dto.FragmentsPayload.of(
          f.getSnapshotVersion(), f.getStartVersion(), f.getEndVersion(), ranges, fragments);
    }
  }

  /**
   * The box server uses an incompatible signature scheme to the wave-protocol
   * libraries. This manager resolves those incompatibilities.
   */
  private static class VersionSignatureManager {
    private static final HashedVersionFactory HASHER =
        new HashedVersionZeroFactoryImpl(new IdURIEncoderDecoder(new ClientPercentEncoderDecoder()));

    /** Most recent signed versions. */
    private final Map<WaveletName, ProtocolHashedVersion> versions = CollectionUtils.newHashMap();

    /**
     * Records a signed server version.
     */
    void updateHistory(WaveletName wavelet, ProtocolHashedVersion update) {
      ProtocolHashedVersion current = versions.get(wavelet);
      if (current != null && current.getVersion() > update.getVersion()) {
        LOG.info("Ignoring superceded hash update: " + update);
        return;
      }
      versions.put(wavelet, update);
    }

    /**
     * Forgets all versions, since a server that was restarted may have lost the
     * most recent ones.
     */
    void clear() {
      versions.clear();
    }

    /**
     * Finds the most recent signed version for a delta.
     */
    ProtocolHashedVersion getServerVersion(WaveletName wavelet, WaveletDelta delta) {
      if (delta.getTargetVersion().getVersion() == 0) {
        return serialize(HASHER.createVersionZero(wavelet));
      } else {
        ProtocolHashedVersion current = versions.get(wavelet);
        Preconditions.checkNotNull(current, "current");
        double prevVersion = current.getVersion();
        double deltaVersion = delta.getTargetVersion().getVersion();
        if (deltaVersion != prevVersion) {
          if (delta.getTargetVersion().getHistoryHash().length > 0) {
            // The delta targets an older version that the server has signed. A
            // client that resumes a wave submits deltas again if the server has
            // lost them, and the server transforms them to the current version.
            return serialize(delta.getTargetVersion());
          }
          throw new IllegalArgumentException(
              "Client delta expressed against non-server version.  Server version: " + prevVersion
                  + ", client delta: " + deltaVersion);
        }
        return current;
      }
    }
  }

  private final WaveId waveId;
  private final RemoteViewServiceMultiplexer mux;
  private final DocumentFactory<?> docFactory;
  private final VersionSignatureManager versions = new VersionSignatureManager();
  private final WaveViewDisconnectTracker disconnectTracker = new WaveViewDisconnectTracker();

  /** Filter for client-side filtering. */
  // TODO: remove after Issue 124 is addressed.
  // http://code.google.com/p/wave-protocol/issues/detail?id=124
  private IdFilter filter;

  /** Callback once opened. */
  private OpenCallback callback;

  private AsyncCallContext openContext;

  /**
   * Whether the open request has left the client. While it is false the request
   * waits for a connection, and failed attempts to connect do not affect it.
   */
  private boolean openSent;

  /** Registration for the per-wave network handler; removed on {@link #viewClose}. */
  private HandlerRegistration networkHandlerRegistration;

  /**
   * Creates a service.
   *
   * @param waveId wave this service serves
   * @param mux underlying communication channel
   * @param docFactory document factory to use when deserializing snapshots
   */
  public RemoteWaveViewService(WaveId waveId, RemoteViewServiceMultiplexer mux,
      DocumentFactory<?> docFactory) {
    this.waveId = waveId;
    this.mux = mux;
    this.docFactory = docFactory;
  }

  //
  // ViewService API.
  //

  @Override
  public void viewOpen(final IdFilter filter,
      final Map<WaveletId, List<HashedVersion>> knownWavelets, final OpenCallback callback) {
    LOG.info("viewOpen called on " + waveId + " with " + filter);
    ensureNetworkHandlerRegistration();

    // Some legacy hack. Important updates are sent to a "dummy+root" wavelet.
    // TODO: remove this once Issue 125 is fixed.
    // http://code.google.com/p/wave-protocol/issues/detail?id=125
    Set<String> newPrefixes = new HashSet<String>(filter.getPrefixes());
    newPrefixes.add("dummy");
    this.filter = IdFilter.of(filter.getIds(), newPrefixes);
    this.callback = callback;
    disconnectTracker.onStreamOpened(callback);
    versions.clear();
    openSent = mux.isConnected();

    openContext = AsyncCallContext.start("ProtocolOpenRequest");
    // Optional initial viewport hints from flags
    String start = null, dir = null; int limit = 0;
    try {
      start = org.waveprotocol.wave.client.util.ClientFlags.get().initialViewportStartBlipId();
      dir = org.waveprotocol.wave.client.util.ClientFlags.get().initialViewportDirection();
      Integer lim = org.waveprotocol.wave.client.util.ClientFlags.get().initialViewportLimit();
      limit = (lim != null && lim > 0) ? lim : 0;
    } catch (Throwable ignored) {}
    if ((start != null && !start.isEmpty()) || (dir != null && !dir.isEmpty()) || limit > 0) {
      mux.open(waveId, filter, this, knownWavelets, start, dir, limit);
    } else {
      mux.open(waveId, filter, this, knownWavelets);
    }
  }

  @Override
  public String viewSubmit(final WaveletName wavelet, WaveletDelta delta, String channelId,
      final SubmitCallback callback) {
    ProtocolSubmitRequestJsoImpl submitRequest = ProtocolSubmitRequestJsoImpl.create();
    submitRequest.setWaveletName(serialize(wavelet));
    submitRequest.setDelta(serialize(wavelet, delta));
    submitRequest.setChannelId(channelId);

    final AsyncCallContext callContext = AsyncCallContext.start("SubmitRequest");
    mux.submit(submitRequest, new SubmitResponseCallback() {
      @Override
      public void run(ProtocolSubmitResponse response) {
        callContext.stop();
        // Check for server-side submit failure: the response carries an error
        // message and no resulting version when the delta was rejected.
        if (response.hasErrorMessage() && response.getErrorMessage() != null
            && !response.getErrorMessage().isEmpty()) {
          HashedVersion resultVersion = HashedVersion.unsigned(0);
          if (response.hasHashedVersionAfterApplication()) {
            resultVersion =
                WaveletOperationSerializer.deserialize(response.getHashedVersionAfterApplication());
            versions.updateHistory(wavelet, response.getHashedVersionAfterApplication());
          }
          callback.onSuccess(resultVersion, response.getOperationsApplied(),
              response.getErrorMessage(), ResponseCode.INTERNAL_ERROR);
          return;
        }
        HashedVersion resultVersion = HashedVersion.unsigned(0);
        if (response.hasHashedVersionAfterApplication()) {
          resultVersion =
              WaveletOperationSerializer.deserialize(response.getHashedVersionAfterApplication());
          versions.updateHistory(wavelet, response.getHashedVersionAfterApplication());
        }
        callback.onSuccess(resultVersion, response.getOperationsApplied(), null, ResponseCode.OK);
      }
    });

    // We don't support the getDebugProfiling thing anyway.
    return null;
  }

  @Override
  public void viewClose(final WaveId waveId, final String channelId, final CloseCallback callback) {
    Preconditions.checkArgument(this.waveId.equals(waveId), "this.waveId.equals(waveId)");
    LOG.info("closing channel " + waveId);
    stopOpenContext();
    disconnectTracker.onStreamClosed();
    removeNetworkHandlerRegistration();
    callback.onSuccess();
    mux.close(waveId, this);
  }

  @Override
  public String debugGetProfilingInfo(final String requestId) {
    throw new UnsupportedOperationException();
  }

  //
  // Incoming updates.
  //

  @Override
  public void onWaveletUpdate(ProtocolWaveletUpdate update) {
    if (shouldAccept(update)) {
      // Update last-known-version map, so that outgoing deltas can be
      // appropriately rewritten.
      if (update.hasResultingVersion()) {
        versions.updateHistory(getTarget(update), update.getResultingVersion());
      }

      // Adapt broken parts of the box server, to make them speak the proper
      // wave protocol:
      // 1. Channel id must be in its own message.
      // 2. Synthesize the open-finished marker that the box server leaves out.
      if (update.hasChannelId()
          && (update.hasCommitNotice() || update.hasMarker() || update.hasSnapshot() || update
              .getAppliedDeltaSize() > 0)) {
        ProtocolWaveletUpdate fake = ProtocolWaveletUpdateJsoImpl.create();
        fake.setChannelId(update.getChannelId());
        update.clearChannelId();
        callback.onUpdate(deserialize(fake));
        callback.onUpdate(deserialize(update));
      } else {
        if (update.hasMarker()) {
          stopOpenContext();
        }
        callback.onUpdate(deserialize(update));
      }
    }
  }

  private WaveViewServiceUpdateImpl deserialize(ProtocolWaveletUpdate update) {
    return new WaveViewServiceUpdateImpl(update);
  }

  private void stopOpenContext() {
    if (openContext != null) {
      openContext.stop();
      openContext = null;
    }
  }

  private void ensureNetworkHandlerRegistration() {
    if (networkHandlerRegistration == null) {
      networkHandlerRegistration = ClientEvents.get().addNetworkStatusEventHandler(
          new NetworkStatusEventHandler() {
            @Override
            public void onNetworkStatus(NetworkStatusEvent event) {
              ConnectionStatus status = event.getStatus();
              if (status == ConnectionStatus.CONNECTED
                  || status == ConnectionStatus.RECONNECTED) {
                openSent = true;
              } else if (openSent && (status == ConnectionStatus.DISCONNECTED
                  || status == ConnectionStatus.NEVER_CONNECTED)) {
                stopOpenContext();
                disconnectTracker.onSocketDisconnected();
              }
            }
          });
    }
  }

  private void removeNetworkHandlerRegistration() {
    if (networkHandlerRegistration != null) {
      networkHandlerRegistration.removeHandler();
      networkHandlerRegistration = null;
    }
  }

  /** @return the target wavelet of an update. */
  private WaveletName getTarget(ProtocolWaveletUpdate update) {
    WaveletName name = deserialize(update.getWaveletName());
    Preconditions.checkState(name.waveId.equals(waveId), "name.waveId.equals(waveId)");
    return name;
  }

  /** @return true if this update matches this service's filter. */
  private boolean shouldAccept(ProtocolWaveletUpdate update) {
    return IdFilter.accepts(filter, getTarget(update).waveletId);
  }

  //
  // Serialization.
  //

  private ProtocolWaveletDelta serialize(WaveletName wavelet, WaveletDelta delta) {
    ProtocolWaveletDeltaJsoImpl protocolDelta = ProtocolWaveletDeltaJsoImpl.create();
    for (WaveletOperation op : delta) {
      protocolDelta.addOperation(WaveletOperationSerializer.serialize(op));
    }
    protocolDelta.setAuthor(delta.getAuthor().getAddress());
    protocolDelta.setHashedVersion(versions.getServerVersion(wavelet, delta));
    return protocolDelta;
  }

  private static List<TransformedWaveletDelta> deserialize(
      List<? extends ProtocolWaveletDelta> deltas, ProtocolHashedVersion end) {
    if (deltas == null) {
      return null;
    } else {
      List<TransformedWaveletDelta> parsed = new ArrayList<TransformedWaveletDelta>();
      for (int i = 0; i < deltas.size(); i++) {
        ProtocolWaveletDelta delta = deltas.get(i);
        ProtocolHashedVersion thisEnd =
            i < deltas.size() - 1 ? deltas.get(i + 1).getHashedVersion() : end;
        HashedVersion endVersion = thisEnd != null
            ? WaveletOperationSerializer.deserialize(thisEnd)
            : computeDerivedEndVersion(delta);
        parsed.add(WaveletOperationSerializer.deserialize(delta, endVersion));
      }
      return parsed;
    }
  }

  /**
   * Derives an end version from a delta's applied-at version + operation count.
   * Used when the next delta's hashed version or the update's resultingVersion
   * is absent. Throws if the delta itself has no hashed version, since there is
   * then no safe basis for a fallback.
   */
  private static HashedVersion computeDerivedEndVersion(ProtocolWaveletDelta delta) {
    ProtocolHashedVersion deltaVersion = delta.getHashedVersion();
    if (deltaVersion == null) {
      throw new IllegalArgumentException(
          "Missing end version and delta hashed version when deserializing wavelet delta");
    }
    long appliedAt = (long) deltaVersion.getVersion();
    int opCount = delta.getOperationSize();
    return HashedVersion.unsigned(appliedAt + opCount);
  }

  private ObservableWaveletData deserialize(WaveId waveId, WaveletSnapshot snapshot) {
    WaveletId id;
    try {
      id = ModernIdSerialiser.INSTANCE.deserialiseWaveletId(snapshot.getWaveletId());
    } catch (InvalidIdException e) {
      throw new IllegalArgumentException(e);
    }
    ParticipantId creator = getSnapshotCreator(snapshot);
    HashedVersion version = deserialize(snapshot.getVersion());
    long lmt = snapshot.getLastModifiedTime();
    long ctime = snapshot.getCreationTime();
    long lmv = version.getVersion();

    WaveletDataImpl waveletData =
        new WaveletDataImpl(id, creator, ctime, lmv, version, lmt, waveId, docFactory);
    for (String participant : snapshot.getParticipantId()) {
      waveletData.addParticipant(new ParticipantId(participant));
    }
    for (DocumentSnapshot docSnapshot : snapshot.getDocument()) {
      deserialize(waveletData, docSnapshot);
    }
    return waveletData;
  }

  private static ParticipantId getSnapshotCreator(WaveletSnapshot snapshot) {
    String creator = snapshot.getCreator();
    if (creator != null && !creator.isEmpty()) {
      return ParticipantId.ofUnsafe(creator);
    }
    return ParticipantId.ofUnsafe(snapshot.getParticipantId(0));
  }

  private static void deserialize(WaveletDataImpl waveletData, DocumentSnapshot docSnapshot) {
    DocInitialization content =
        DocOpUtil.asInitialization(WaveletOperationSerializer.deserialize(docSnapshot
            .getDocumentOperation()));
    String docId = docSnapshot.getDocumentId();
    ParticipantId author = ParticipantId.ofUnsafe(docSnapshot.getAuthor());
    List<ParticipantId> contributors = new ArrayList<>();
    for (String contributor : docSnapshot.getContributor()) {
      contributors.add(ParticipantId.ofUnsafe(contributor));
    }
    long lmt = docSnapshot.getLastModifiedTime();
    long lmv = docSnapshot.getLastModifiedVersion();
    waveletData.createDocument(docId, author, contributors, content, lmt, lmv);
  }

  private static String serialize(WaveletName wavelet) {
    return RemoteViewServiceMultiplexer.serialize(wavelet);
  }

  private static WaveletName deserialize(String wavelet) {
    WaveletName name = RemoteViewServiceMultiplexer.deserialize(wavelet);
    return name;
  }

  private static ProtocolHashedVersion serialize(HashedVersion version) {
    return WaveletOperationSerializer.serialize(version);
  }

  private static HashedVersion deserialize(ProtocolHashedVersion version) {
    if (version == null) {
      return null;
    }
    return WaveletOperationSerializer.deserialize(version);
  }
}
