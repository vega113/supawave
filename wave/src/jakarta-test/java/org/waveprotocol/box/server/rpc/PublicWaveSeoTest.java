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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

import com.typesafe.config.ConfigFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.json.JSONObject;
import org.junit.Test;
import org.waveprotocol.box.server.frontend.CommittedWaveletSnapshot;
import org.waveprotocol.box.server.robots.operations.TestingWaveletData;
import org.waveprotocol.box.server.waveserver.AnalyticsRecorder;
import org.waveprotocol.box.server.waveserver.WaveletProvider;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.version.HashedVersion;
import org.waveprotocol.wave.model.wave.ParticipantId;

public class PublicWaveSeoTest {
  private static final String DOMAIN = "example.com";
  private static final WaveId ID = WaveId.of(DOMAIN, "w+test");
  private static final WaveletId ROOT = WaveletId.of(DOMAIN, "conv+root");
  private final WaveletProvider provider = mock(WaveletProvider.class);
  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final HttpServletResponse response = mock(HttpServletResponse.class);
  private final PublicWaveServlet servlet = new PublicWaveServlet(
      ConfigFactory.parseString("core.public_url = \"https://example.com\""), DOMAIN,
      provider, new AnalyticsRecorder());
  private final TestingWaveletData data = new TestingWaveletData(
      ID, ROOT, ParticipantId.ofUnsafe("alice@example.com"), true);

  @Test
  public void directoryRedirectIsPermanentAndContextRelative() throws Exception {
    when(request.getPathInfo()).thenReturn("/");
    when(request.getContextPath()).thenReturn("/site");
    servlet.doGet(request, response);
    verify(response).setStatus(301);
    verify(response).setHeader("Location", "/site/public");
    verifyZeroInteractions(provider);
  }

  @Test
  public void invalidAndPrivateWavesStillReturnNotFound() throws Exception {
    when(request.getPathInfo()).thenReturn(null, "/broken", "/" + ID.serialise());
    for (int i = 0; i < 3; i++) {
      servlet.doGet(request, response);
    }
    verify(response, times(3)).sendError(eq(404), anyString());
    verify(provider, never()).getSnapshot(any());
    verify(response, never()).getWriter();
  }

  private String render() throws Exception {
    WaveletName name = WaveletName.of(ID, ROOT);
    when(request.getPathInfo()).thenReturn("/" + ID.serialise());
    when(provider.checkAccessPermission(eq(name), any())).thenReturn(true);
    when(provider.getSnapshot(name)).thenReturn(new CommittedWaveletSnapshot(
        data.copyWaveletData().get(0), HashedVersion.unsigned(0)));
    StringWriter output = new StringWriter();
    when(response.getWriter()).thenReturn(new PrintWriter(output));
    servlet.doGet(request, response);
    verify(response).setStatus(200);
    return output.toString();
  }

  @Test
  public void discussionContainsTheCompleteVisibleOriginalOnly() throws Exception {
    String body = "波".repeat(1100) + " end";
    data.appendBlipWithXml("News &amp; &quot;tips&quot; &lt;/script&gt;<line/>" + body);
    data.appendBlipWithText("Reply only");
    String html = render();
    assertTrue(html.contains("<p>" + body + "</p>"));
    assertTrue(html.contains("<p>Reply only</p>"));

    String tag = "<script type=\"application/ld+json\">";
    int index = html.indexOf(tag);
    assertTrue(index >= 0);
    String json = html.substring(index + tag.length(), html.indexOf("</script>", index));
    JSONObject post = new JSONObject(json);
    assertEquals("DiscussionForumPosting", post.getString("@type"));
    assertEquals("News & \"tips\" </script>\n" + body, post.getString("text"));
  }

  @Test
  public void blankOriginalDoesNotPromoteAReplyToThePost() throws Exception {
    data.appendBlipWithText("   ");
    data.appendBlipWithText("Reply only");
    String html = render();
    assertTrue(html.contains("<p>Reply only</p>"));
    assertFalse(html.contains("DiscussionForumPosting"));
  }

  @Test
  public void usesFirstLineAndSkipsRepeatedHeading() throws Exception {
    data.appendBlipWithXml("News &amp; tips<line/>News &amp; tips<line/>Try   &lt;this&gt;");
    data.appendBlipWithText("and that");
    String html = render();
    assertTrue(html.contains("<title>News &amp; tips - SupaWave</title>"));
    assertTrue(html.contains("og:title\" content=\"News &amp; tips\""));
    assertTrue(html.contains("twitter:description\" content=\"Try &lt;this&gt; · and that\""));
    assertTrue(html.contains("name=\"description\" content=\"Try &lt;this&gt; · and that\""));
    assertTrue(html.contains("<p>Try   &lt;this&gt;</p>"));
  }

  @Test
  public void truncatesUnicodeWithoutCuttingSurrogates() {
    assertEquals("A🌊🌊…", PublicWaveServlet.abbreviate("A" + "🌊".repeat(100), 4));
    assertEquals("A short…", PublicWaveServlet.abbreviate("A short introduction", 11));
  }

  @Test
  public void rendersBoundedUnicodeTitleAndDescription() throws Exception {
    data.appendBlipWithText("波".repeat(100));
    data.appendBlipWithText("海".repeat(220));
    String html = render();
    assertTrue(html.contains("<title>" + "波".repeat(69) + "… - SupaWave</title>"));
    assertTrue(html.contains("og:description\" content=\"" + "海".repeat(159) + "…\""));
  }

  @Test
  public void prefersIntroductoryParagraphOverSubtitle() throws Exception {
    String intro = "Learn how to work on a shared document with your team in real time.";
    data.appendBlipWithXml("Collaboration<line/>Working together<line/>" + intro);
    String html = render();
    assertTrue(html.contains("og:description\" content=\"" + intro + "\""));
  }

  @Test
  public void singleLongParagraphProvidesItsOwnDescription() throws Exception {
    String paragraph = "Collaborate in real time and track every decision across all your "
        + "projects in one shared workspace.";
    data.appendBlipWithText(paragraph);
    String html = render();
    assertTrue(html.contains("… - SupaWave</title>"));
    assertTrue(html.contains("name=\"description\" content=\"" + paragraph + "\""));
  }

  @Test
  public void emptyWaveStillHasUsefulMetadata() throws Exception {
    String html = render();
    assertFalse(html.contains("DiscussionForumPosting"));
    assertTrue(html.contains("<title>Public wave - SupaWave</title>"));
    assertTrue(html.contains("name=\"description\" content=\"Read this public wave on SupaWave.\""));
  }
}
