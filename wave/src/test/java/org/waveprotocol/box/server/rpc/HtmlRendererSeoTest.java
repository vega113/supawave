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

import com.typesafe.config.ConfigFactory;
import java.util.List;
import org.junit.Test;
import org.waveprotocol.box.server.authentication.email.PublicBaseUrlResolver;

public final class HtmlRendererSeoTest {

  private static final String SITE = "https://supawave.ai";

  @Test
  public void landingPageIncludesCanonicalAndOpenGraph() {
    String html = HtmlRenderer.renderLandingPage("supawave.ai", "", SITE);
    assertTrue(html.contains("<link rel=\"canonical\" href=\"https://supawave.ai/\">"));
    assertTrue(html.contains("<meta property=\"og:title\""));
    assertTrue(html.contains("<meta property=\"og:description\""));
    assertTrue(html.contains("<meta property=\"og:url\" content=\"https://supawave.ai/\">"));
    assertTrue(html.contains("<meta property=\"og:type\" content=\"website\">"));
    assertFalse(html.contains("og-image.png"));
  }

  @Test
  public void legalPagesIncludeDescriptionCanonicalAndOpenGraph() {
    assertLegal(HtmlRenderer.renderTermsPage(SITE), "Terms of Service - SupaWave",
        "/terms");
    assertLegal(HtmlRenderer.renderPrivacyPage(SITE), "Privacy Policy - SupaWave",
        "/privacy");
    assertLegal(HtmlRenderer.renderContactPage(SITE), "Contact Us - SupaWave",
        "/contact");
    assertLegal(
        HtmlRenderer.renderContactPage("a@b.c", "Ada", "supawave.ai", SITE),
        "Contact Us - SupaWave",
        "/contact");
  }

  private static void assertLegal(String html, String title, String path) {
    assertTrue(html.contains("<meta name=\"description\""));
    assertTrue(html.contains("<link rel=\"canonical\" href=\"" + SITE + path + "\">"));
    assertTrue(html.contains("<meta property=\"og:title\" content=\"" + title + "\">"));
    assertTrue(html.contains("<meta property=\"og:url\" content=\"" + SITE + path + "\">"));
    assertTrue(html.contains("<meta property=\"og:type\" content=\"website\">"));
    assertFalse(html.contains("og-image.png"));
  }

  @Test
  public void publicWavePageUsesCanonicalAndOmitsMissingOgImage() {
    String html = HtmlRenderer.renderPublicWavePage(
        "Hello",
        "A public wave",
        SITE + "/wave/supawave.ai/w+abc",
        SITE,
        "supawave.ai/w+abc",
        "ada@supawave.ai",
        "2026-11-29",
        "2026-11-29",
        "Hello body",
        "supawave.ai");
    assertTrue(html.contains(
        "<link rel=\"canonical\" href=\"" + SITE + "/wave/supawave.ai/w+abc\">"));
    assertTrue(html.contains(
        "<meta property=\"og:url\" content=\"" + SITE + "/wave/supawave.ai/w+abc\">"));
    assertFalse(html.contains("og-image.png"));
    assertFalse(html.contains("twitter:image"));
    assertFalse(html.contains("0.0.0.0"));
    assertFalse(html.contains("DiscussionForumPosting"));
  }

  @Test
  public void publicWaveWithBlipsInvitesReadersToBeta() {
    String html = HtmlRenderer.renderPublicWavePageWithBlips(
        "Hello", "Wave", SITE + "/wave/supawave.ai/w+abc", SITE, "supawave.ai/w+abc",
        "ada@supawave.ai", "2026-11-29", "2026-11-29", List.of(), "supawave.ai");
    assertTrue(html.contains("Join the free Threadfold beta"));
    assertFalse(html.contains("DiscussionForumPosting"));
  }

  @Test
  public void publicDirectoryUsesSelfCanonicalForEachPage() {
    for (int page : new int[] {1, 2}) {
      String html = HtmlRenderer.renderPublicDirectoryPage(
          "supawave.ai", SITE, List.of(), page, false, page > 1, 0);
      String path = page == 1 ? "/public" : "/public?page=2";
      assertTrue(html.contains("<link rel=\"canonical\" href=\"" + SITE + path + "\">"));
      assertEquals(html.indexOf("rel=\"canonical\""), html.lastIndexOf("rel=\"canonical\""));
      assertTrue(html.contains("Join the free Threadfold beta"));
    }
  }

  @Test
  public void landingPageIncludesSisterProjectLinksWithoutNofollow() {
    String html = HtmlRenderer.renderLandingPage("supawave.ai", "", SITE);
    String referral = "?utm_source=supawave&amp;utm_medium=referral&amp;utm_campaign=sister_project";
    String heroLink = "<a href=\"https://app.threadfold.ai/" + referral
        + "\">Join the free Threadfold beta</a>";
    String footerLink = "<a href=\"https://threadfold.ai/" + referral + "\">Threadfold</a>";
    assertTrue(html.contains(heroLink));
    assertTrue(html.contains("Sister project: " + footerLink));
    assertTrue(html.contains("<div class=\"hero-sister\" data-nosnippet>"));
    assertTrue(html.contains("class=\"landing-footer-sister\""));
    int first = html.indexOf("threadfold.ai");
    int second = html.indexOf("threadfold.ai", first + 1);
    int third = html.indexOf("threadfold.ai", second + 1);
    assertTrue(first >= 0);
    assertTrue(second >= 0);
    assertEquals(-1, third);
    int heroAnchor = html.indexOf(heroLink);
    while (heroAnchor >= 0) {
      int start = html.lastIndexOf("<a ", heroAnchor);
      int end = html.indexOf("</a>", heroAnchor) + 4;
      String anchor = html.substring(start, end);
      assertFalse(anchor.contains("nofollow"));
      heroAnchor = html.indexOf(heroLink, heroAnchor + 1);
    }
    assertFalse(HtmlRenderer.renderTermsPage(SITE).toLowerCase().contains("threadfold"));
    assertFalse(HtmlRenderer.renderPrivacyPage(SITE).toLowerCase().contains("threadfold"));
    assertFalse(HtmlRenderer.renderContactPage(SITE).toLowerCase().contains("threadfold"));
  }

  @Test
  public void legalCanonicalDoesNotJoinQueryFromPublicUrl() {
    String site = PublicBaseUrlResolver.resolve(ConfigFactory.parseString(
        "core.public_url = \"https://supawave.ai?source=mail#frag\"\n"));
    assertEquals(SITE, site);
    String html = HtmlRenderer.renderTermsPage(site);
    assertTrue(html.contains("<link rel=\"canonical\" href=\"https://supawave.ai/terms\">"));
    assertFalse(html.contains("source=mail"));
    assertFalse(html.contains("https://supawave.ai?source=mail/terms"));
  }
}
