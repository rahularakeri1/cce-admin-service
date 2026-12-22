package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ScreenCatalogTest {

  @Test
  void everyRowHasAValidMethodAndPathAndNoneIsRepeatedWithinAScreen() {
    for (ScreenCatalog.Screen screen : ScreenCatalog.all()) {
      Set<String> seen = new HashSet<>();
      for (ScreenCatalog.Row row : ScreenCatalog.rowsOf(screen)) {
        assertThat(row.method()).as(screen.key()).isIn("GET", "POST", "PUT", "PATCH", "DELETE");
        assertThat(row.uriPattern()).as(screen.key()).startsWith("/").doesNotContain(" ");
        assertThat(seen.add(row.key())).as(screen.key() + " repeats " + row.key()).isTrue();
      }
    }
  }

  @Test
  void everyMenuExceptTheTwoManagementTabsHasAScreenWithRows() {
    for (MenuCatalog.Entry menu : MenuCatalog.all()) {
      ScreenCatalog.Screen screen = ScreenCatalog.byKey(menu.key()).orElseThrow();
      assertThat(screen.menuKey()).isEqualTo(menu.key());
      assertThat(screen.group()).isEqualTo(menu.console());
      if (menu.key().equals("admin-users") || menu.key().equals("admin-roles")) {
        assertThat(screen.rows()).isEmpty(); // SUPER_ADMIN's seeded rows cover them
      } else {
        assertThat(screen.rows()).isNotEmpty();
      }
    }
  }

  @Test
  void actionsBelongToTheProtocolsScreen() {
    for (String key : List.of("admin-protocols:view", "admin-protocols:upload", "admin-protocols:retire", "admin-protocols:reindex")) {
      ScreenCatalog.Screen action = ScreenCatalog.byKey(key).orElseThrow();
      assertThat(action.isAction()).isTrue();
      assertThat(action.parent()).isEqualTo("admin-protocols");
      assertThat(action.menuKey()).isNull();
      assertThat(action.rows()).isNotEmpty();
    }
  }

  @Test
  void dataOnlyScreensHaveNoMenu() {
    List<ScreenCatalog.Screen> dataOnly = ScreenCatalog.all().stream().filter(ScreenCatalog.Screen::isDataOnly).toList();
    assertThat(dataOnly).extracting(ScreenCatalog.Screen::key).containsExactly("practitioners", "intelligence", "exports");
    dataOnly.forEach(s -> assertThat(s.menuKey()).isNull());
    dataOnly.forEach(s -> assertThat(MenuCatalog.byKey(s.key())).isEmpty());
  }

  @Test
  void everyInsightsScreenNeedsTheHeaderLookupsAndTheFirstScreenOwnsThem() {
    List<ScreenCatalog.Needed> needed = ScreenCatalog.neededRows(List.of("facilities", "dashboard"));
    assertThat(needed).filteredOn(n -> n.row().uriPattern().endsWith("lookups/districts")).singleElement()
        .satisfies(n -> assertThat(n.category()).isEqualTo("screen:dashboard"));
    assertThat(needed).filteredOn(n -> n.row().uriPattern().equals("/v1/insights/facilities/adoption")).singleElement()
        .satisfies(n -> assertThat(n.category()).isEqualTo("screen:dashboard"));
  }

  @Test
  void ticketingProtocolsImpliesViewAndNoLookupsAreAddedForAdminScreens() {
    assertThat(ScreenCatalog.withImplied(List.of("admin-protocols"))).containsExactly("admin-protocols", "admin-protocols:view");
    assertThat(ScreenCatalog.neededRows(List.of("admin-protocols"))).extracting(n -> n.row().uriPattern())
        .containsExactly("/v1/protocol/protocol-definitions", "/v1/protocol/protocol-definitions/*");
  }
}
