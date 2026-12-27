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
package org.waveprotocol.box.server.rpc;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.typesafe.config.Config;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import org.waveprotocol.box.server.authentication.email.PublicBaseUrlResolver;
import org.waveprotocol.box.server.CoreSettingsNames;
import org.waveprotocol.box.server.frontend.CommittedWaveletSnapshot;
import org.waveprotocol.box.server.rpc.PublicWaveBlipRenderer.BlipInfo;
import org.waveprotocol.box.server.waveserver.AnalyticsRecorder;
import org.waveprotocol.box.server.waveserver.WaveletProvider;
import org.waveprotocol.box.server.waveserver.WaveServerException;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.wave.ParticipantId;
import org.waveprotocol.wave.model.wave.ParticipantIdUtil;
import org.waveprotocol.wave.model.wave.data.ReadableWaveletData;
import org.waveprotocol.wave.util.logging.Log;

/**
 * Serves public wave pages at {@code /wave/{waveId}} with SEO-optimized
 * server-side rendered HTML including Open Graph, Twitter Card, and JSON-LD
 * structured data meta tags. Only waves that include the shared domain
 * participant (i.e. public waves) are accessible through this endpoint.
 *
 * <p>Authenticated users who visit this URL are also served the SSR page
 * (they can follow the link into the full client). Unauthenticated visitors
 * get the same SEO-friendly page which includes a call-to-action to sign in.
 */
@Singleton
public final class PublicWaveServlet extends HttpServlet {

  private static final Log LOG = Log.get(PublicWaveServlet.class);
  private static final int MAX_TITLE_LENGTH = 70;
  private static final int MAX_DESCRIPTION_LENGTH = 160;

  private final String siteUrl;
  private final String waveDomain;
  private final WaveletProvider waveletProvider;
  private final ParticipantId sharedDomainParticipant;
  private final AnalyticsRecorder analyticsRecorder;

  @Inject
  public PublicWaveServlet(
      Config config,
      @Named(CoreSettingsNames.WAVE_SERVER_DOMAIN) String waveDomain,
      WaveletProvider waveletProvider,
      AnalyticsRecorder analyticsRecorder) {
    this.siteUrl = PublicBaseUrlResolver.resolve(config);
    this.waveDomain = waveDomain;
    this.waveletProvider = waveletProvider;
    this.sharedDomainParticipant =
        ParticipantIdUtil.makeUnsafeSharedDomainParticipantId(waveDomain);
    this.analyticsRecorder = analyticsRecorder;
  }

  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
    // Extract wave ID from path: /wave/{waveId}
    String pathInfo = req.getPathInfo();
    if ("/".equals(pathInfo)) {
      resp.setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
      resp.setHeader("Location", req.getContextPath() + "/public");
      return;
    }
    if (pathInfo == null || pathInfo.length() <= 1) {
      resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Wave ID required");
      return;
    }
    String waveIdStr = pathInfo.substring(1); // strip leading /

    // Parse the wave ID
    WaveId waveId;
    try {
      waveId = WaveId.deserialise(waveIdStr);
    } catch (Exception e) {
      resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Invalid wave ID");
      return;
    }

    // Get the conv+root wavelet
    WaveletId rootWaveletId = WaveletId.of(waveId.getDomain(), "conv+root");
    WaveletName waveletName = WaveletName.of(waveId, rootWaveletId);

    // Check that the wave is public (shared domain participant has access)
    try {
      if (!waveletProvider.checkAccessPermission(waveletName, sharedDomainParticipant)) {
        resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Wave not found");
        return;
      }
    } catch (WaveServerException e) {
      LOG.warning("Error checking access for public wave: " + waveIdStr, e);
      resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      return;
    }

    // Fetch the snapshot
    CommittedWaveletSnapshot committedSnapshot;
    try {
      committedSnapshot = waveletProvider.getSnapshot(waveletName);
    } catch (WaveServerException e) {
      LOG.warning("Error fetching snapshot for public wave: " + waveIdStr, e);
      resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      return;
    }

    if (committedSnapshot == null) {
      resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Wave not found");
      return;
    }

    ReadableWaveletData snapshot = committedSnapshot.snapshot;

    // Keep the heading separate from the body, including when replies follow it.
    StringBuilder preview = new StringBuilder();
    List<BlipInfo> blips = PublicWaveBlipRenderer.renderBlips(snapshot, preview);
    if (!preview.isEmpty() && Character.isHighSurrogate(preview.charAt(preview.length() - 1))) {
      preview.setLength(preview.length() - 1);
    }
    List<String> lines = preview.toString().lines()
        .map(line -> line.replaceAll("(?U)\\s+", " ").trim())
        .filter(line -> !line.isEmpty())
        .toList();
    String heading = lines.isEmpty() ? "Public wave" : lines.get(0);
    String title = abbreviate(heading, MAX_TITLE_LENGTH);
    // Prefer a complete introductory paragraph over a short subtitle.
    List<String> paragraphs = lines.stream().skip(1).dropWhile(heading::equals).toList();
    String body = paragraphs.stream().limit(2).filter(line -> line.length() >= 60)
        .findFirst().orElseGet(() -> String.join(" · ", paragraphs));
    if (body.isEmpty() && !title.equals(heading)) {
      body = heading;
    }
    String description = body.isEmpty()
        ? "Read this public wave on SupaWave." : abbreviate(body, MAX_DESCRIPTION_LENGTH);

    // Get author and timestamps
    String author = snapshot.getCreator() != null
        ? snapshot.getCreator().getAddress() : "";
    long creationTime = snapshot.getCreationTime();
    long lastModifiedTime = snapshot.getLastModifiedTime();

    SimpleDateFormat iso8601 = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'");
    iso8601.setTimeZone(TimeZone.getTimeZone("UTC"));
    String datePublished = creationTime > 0 ? iso8601.format(new Date(creationTime)) : null;
    String dateModified = lastModifiedTime > 0 ? iso8601.format(new Date(lastModifiedTime)) : null;

    String canonicalUrl = siteUrl + "/wave/" + waveIdStr;

    // Render the page
    String html = HtmlRenderer.renderPublicWavePageWithBlips(
        title, description, canonicalUrl, siteUrl, waveIdStr,
        author, datePublished, dateModified, blips, waveDomain);

    resp.setStatus(HttpServletResponse.SC_OK);
    resp.setContentType("text/html; charset=UTF-8");
    // Use no-cache so browsers revalidate on every request. This ensures that
    // waves toggled to private immediately return 404 instead of serving stale
    // cached content for up to 5 minutes.
    resp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
    resp.setHeader("Pragma", "no-cache");
    analyticsRecorder.incrementPageViews(System.currentTimeMillis());
    resp.getWriter().write(html);
  }

  static String abbreviate(String text, int limit) {
    if (text.codePointCount(0, text.length()) <= limit) {
      return text;
    }
    int end = text.offsetByCodePoints(0, limit - 1);
    int space = text.lastIndexOf(' ', end);
    return text.substring(0, space > end / 2 ? space : end).stripTrailing() + "…";
  }
}
