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
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("127.0.0.1"));
    assertFalse(PublicBaseUrlResolver.isWildcardBindHost("supawave.ai"));
    assertFalse(PublicBaseUrlResolver.isUsableHostPort("0.0.0.0:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableHostPort("[::]:9898"));
    assertTrue(PublicBaseUrlResolver.isUsableHostPort("127.0.0.1:9898"));
    assertFalse(PublicBaseUrlResolver.isUsableAbsoluteUrl("http://0.0.0.0:9898"));
    assertTrue(PublicBaseUrlResolver.isUsableAbsoluteUrl("https://supawave.ai"));
  }
}
