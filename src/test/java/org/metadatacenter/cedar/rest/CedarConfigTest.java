package org.metadatacenter.cedar.rest;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

final class CedarConfigTest
{
  @Test void only_an_absent_or_blank_base_selects_the_production_default()
  {
    String production = "https://resource.metadatacenter.org";
    String fallback = production + ":443 (default production, CEDAR_BASE_URL unset or blank)";
    assertEquals(fallback, new CedarConfig(null, null).targetDescription());
    assertEquals(fallback, new CedarConfig(" \t ", "").targetDescription());
    assertEquals(production + ":443 (explicit CEDAR_BASE_URL, production host)",
        new CedarConfig(" " + production + "/// ", null).targetDescription());
    assertEquals("http://RESOURCE.metadatacenter.org.:8080 (explicit CEDAR_BASE_URL, production host)",
        new CedarConfig("HTTP://RESOURCE.metadatacenter.org.:8080", null).targetDescription());
  }

  @Test void production_is_identified_by_the_whole_host_only()
  {
    for (String host : List.of("resource.metadatacenter.orgx", "resource.metadatacenter.org.example",
        "other.resource.metadatacenter.org", "other.example")) {
      CedarConfig config = new CedarConfig("http://" + host + "/resource.metadatacenter.org", null);
      assertEquals("http://" + host + ":80 (explicit CEDAR_BASE_URL, non-root base path hidden)",
          config.targetDescription());
    }
  }

  @Test void the_display_hides_the_path_but_the_request_keeps_it()
  {
    CedarConfig config = new CedarConfig(" https://[::1]:8443/private%2Ftenant/// ", null);
    assertEquals("https://[::1]:8443 (explicit CEDAR_BASE_URL, non-root base path hidden)",
        config.targetDescription());
    assertFalse(config.toString().contains("private"));
    assertEquals("https://[::1]:8443/private%2Ftenant/search",
        new DefaultCedarHttp(config).target("/search").toString());
  }

  @Test void malformed_or_unsafe_targets_never_disclose_input_or_claim_a_default()
  {
    for (String base : List.of("///", "private", "ftp://private", "https:private", "https:///private",
        "https://person:private@host", "https://@private", "https://private?token", "https://private#",
        "https://private?", "https://private/%xx", "https://private host", "https://private%40host",
        "https://private/./api", "https://private/api/../", "http://[::1]:",
        "https://private,host", "https://private..host", "https://:8443/private", "http://[::1%private]",
        "https://private:", "https://private:0", "https://private:-1", "https://private:65536",
        "https://private:9999999999", "https://private:abc", "https://private:80:90")) {
      CedarConfig config = new CedarConfig(base, null);
      assertEquals("invalid CEDAR_BASE_URL (explicit)", config.targetDescription(), base);
      assertFalse(config.toString().contains("private"));
    }
  }
}
