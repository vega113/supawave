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
package org.waveprotocol.box.server.authentication.email;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigResolveOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

public final class PublicBaseUrlResolverTest {

  @Test
  public void prefersConfiguredPublicUrl() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"https://supawave.ai/\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "core.http_frontend_public_address = \"wave.example.test\"\n"
            + "security.enable_ssl = false\n");
    assertEquals("https://supawave.ai", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void skipsWildcardPublicUrlAndUsesPublicAddress() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"http://0.0.0.0:9898\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "core.http_frontend_public_address = \"supawave.ai\"\n"
            + "security.enable_ssl = false\n");
    assertEquals("http://supawave.ai", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void skipsBindAddressWhenPublicUrlAndPublicAddressAreUnset() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n");
    assertEquals(
        "http://" + PublicBaseUrlResolver.DEFAULT_PUBLIC_HOST,
        PublicBaseUrlResolver.resolve(config));
    assertFalse(PublicBaseUrlResolver.resolve(config).contains("0.0.0.0"));
  }

  @Test
  public void usesLoopbackFrontendAddressForLocalDev() {
    Config config = ConfigFactory.parseString(
        "core.http_frontend_addresses = [\"127.0.0.1:9910\"]\n"
            + "security.enable_ssl = false\n");
    assertEquals("http://127.0.0.1:9910", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void usesHttpsWhenSslEnabledAndPublicAddressIsSet() {
    Config config = ConfigFactory.parseString(
        "core.http_frontend_public_address = \"wave.example.com\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = true\n");
    assertEquals("https://wave.example.com", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void rejectsWildcardHosts() {
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("0.0.0.0"));
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("::"));
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("[::]"));
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("0:0:0:0:0:0:0:0"));
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("0::0"));
    assertTrue(PublicBaseUrlResolver.isWildcardBindHost("[0::0]"));
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("127.0.0.1"));
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("::1"));
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("[::1]"));
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("supawave.ai"));
    assertFalse(PublicBaseUrlResolver.isUsableHostPort("0.0.0.0:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableHostPort("[::]:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableHostPort("[0::0]:9898"));
    assertTrue(PublicBaseUrlResolver.isUsableHostPort("127.0.0.1:9898"));
    assertTrue(PublicBaseUrlResolver.isUsableHostPort("[::1]:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableAbsoluteUrl("http://0.0.0.0:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableAbsoluteUrl("http://[0::0]:9898"));
    assertTrue(PublicBaseUrlResolver.isUsableAbsoluteUrl("https://supawave.ai"));
    assertTrue(PublicBaseUrlResolver.isUsableAbsoluteUrl("http://[::1]:9898"));
  }

  @Test
  public void skipsCompressedIpv6UnspecifiedBindAddress() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"\"\n"
            + "core.http_frontend_addresses = [\"[0::0]:9898\"]\n"
            + "core.http_frontend_public_address = \"supawave.ai\"\n"
            + "security.enable_ssl = false\n");
    assertEquals("http://supawave.ai", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void skipsCompressedIpv6UnspecifiedPublicUrl() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"http://[0::0]:9898\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "core.http_frontend_public_address = \"supawave.ai\"\n"
            + "security.enable_ssl = false\n");
    assertEquals("http://supawave.ai", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void acceptsIpv6LoopbackFrontendAddress() {
    Config config = ConfigFactory.parseString(
        "core.http_frontend_addresses = [\"[::1]:9910\"]\n"
            + "security.enable_ssl = false\n");
    assertEquals("http://[::1]:9910", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void stripsQueryAndFragmentFromPublicUrl() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"https://wave.example.com?source=mail#frag\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n");
    assertEquals("https://wave.example.com", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void stripsQueryAndFragmentWithoutDecodingEscapedPathSeparators() {
    Config config = ConfigFactory.parseString(
        "core.public_url = \"https://example.test/team%2Farchive?source=mail#frag\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n");
    assertEquals(
        "https://example.test/team%2Farchive", PublicBaseUrlResolver.resolve(config));
  }

  @Test
  public void deployTemplateKeepsHttpsDefaultWhenEnvOverrideUnset() throws Exception {
    ConfigResolveOptions noEnv = ConfigResolveOptions.defaults().setUseSystemEnvironment(false);
    for (String relative : new String[] {
        "deploy/caddy/application.conf",
        "deploy/contabo/application.conf"
    }) {
      String template = new String(Files.readAllBytes(repoFile(relative)), StandardCharsets.UTF_8);
      assertTrue(relative + " must default public_url then allow WAVE_PUBLIC_URL",
          template.contains("public_url = \"https://wave.example.test\"")
              && template.contains("public_url = ${?WAVE_PUBLIC_URL}"));
      String rendered = template.replace("wave.example.test", "supawave.ai");
      Config config = ConfigFactory.parseString(rendered).resolve(noEnv);
      assertEquals(relative, "https://supawave.ai", config.getString("core.public_url"));
    }
    String compose = new String(
        Files.readAllBytes(repoFile("deploy/caddy/compose.yml")), StandardCharsets.UTF_8);
    assertTrue(
        "compose must pass WAVE_PUBLIC_URL through only when set, with no empty default",
        compose.contains("- WAVE_PUBLIC_URL")
            && !compose.contains("WAVE_PUBLIC_URL:-")
            && !compose.contains("WAVE_PUBLIC_URL: ${WAVE_PUBLIC_URL:-}"));
  }

  @Test
  public void deployTemplateWavePublicUrlOverrideWins() {
    ConfigResolveOptions noEnv = ConfigResolveOptions.defaults().setUseSystemEnvironment(false);
    Config config = ConfigFactory.parseString(
        "WAVE_PUBLIC_URL = \"https://override.example\"\n"
            + "core {\n"
            + "  public_url = \"https://wave.example.test\"\n"
            + "  public_url = ${?WAVE_PUBLIC_URL}\n"
            + "}\n")
        .resolve(noEnv);
    assertEquals("https://override.example", config.getString("core.public_url"));
  }

  private static Path repoFile(String relative) {
    Path dir = Paths.get("").toAbsolutePath().normalize();
    for (int i = 0; i < 8 && dir != null; i++) {
      Path candidate = dir.resolve(relative);
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
      dir = dir.getParent();
    }
    throw new AssertionError(
        "missing " + relative + " from " + Paths.get("").toAbsolutePath());
  }
}
