package org.openphc.cce.admin.service;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.openphc.cce.admin.dto.PermissionInput;

/** The suggestion list is data in code, so these tests are what keeps it honest (docs/design-permission-catalog.md). */
class PermissionCatalogTest {

  private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

  @Test
  void keysAreUniqueAndEveryEntryHasRowsAndText() {
    Set<String> keys = new HashSet<>();
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      assertThat(keys.add(e.key())).as("duplicate key " + e.key()).isTrue();
      assertThat(e.rows()).as(e.key() + " rows").isNotEmpty();
      assertThat(e.label()).as(e.key() + " label").isNotBlank();
      assertThat(e.description()).as(e.key() + " description").isNotBlank();
      assertThat(e.group()).isIn(PermissionCatalog.GROUP_INSIGHTS, PermissionCatalog.GROUP_ADMIN);
    }
  }

  @Test
  void everyMenuKeyIsARealMenuAndEveryAssignableMenuHasAnEntryOfTheSameKey() {
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      if (e.menuKey() != null) {
        assertThat(MenuCatalog.byKey(e.menuKey())).as(e.key() + " menuKey").isPresent();
        assertThat(e.key()).as("an entry with a menu is keyed by it").isEqualTo(e.menuKey());
      }
    }
    // Every Insights page, and the one admin tab a custom role may hold (Protocols). The Users, Roles and Menus tabs are
    // SUPER_ADMIN's alone: this service refuses them to anyone else, so suggesting rows for them would suggest nothing real.
    for (MenuCatalog.Entry m : MenuCatalog.all()) {
      boolean assignable = m.console().equals(MenuCatalog.CONSOLE_INSIGHTS) || m.key().equals("admin-protocols");
      assertThat(PermissionCatalog.byKey(m.key()).isPresent()).as("entry for menu " + m.key()).isEqualTo(assignable);
    }
  }

  @Test
  void everyRowPassesTheSameValidationAsASavedRow() {
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      for (PermissionCatalog.Row r : e.rows()) {
        PermissionInput input = new PermissionInput(r.httpMethod(), r.uriPattern(), r.description(), r.category());
        assertThat(VALIDATOR.validate(input)).as(e.key() + " " + r.httpMethod() + " " + r.uriPattern()).isEmpty();
        assertThat(r.description()).as(e.key() + " row description").isNotBlank();
        assertThat(r.category()).as(e.key() + " row category").isNotBlank();
      }
    }
  }

  @Test
  void noRowIsRepeatedInsideAnEntry_andTheSameRowReadsTheSameEverywhere() {
    java.util.Map<String, String> textOf = new java.util.HashMap<>();
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      Set<String> seen = new HashSet<>();
      for (PermissionCatalog.Row r : e.rows()) {
        String id = r.httpMethod() + " " + r.uriPattern();
        assertThat(seen.add(id)).as(e.key() + " repeats " + id).isTrue();
        // rows shared by several screens are matched by method + pattern, so they must carry one description and category
        String text = r.description() + "|" + r.category();
        assertThat(textOf.computeIfAbsent(id, k -> text)).as(id).isEqualTo(text);
      }
    }
  }

  @Test
  void onlyWhatTheConsolesReallyDo_readsOnInsights_getAndPostOnProtocols_andNothingOnTheAdminManagementApi() {
    for (PermissionCatalog.Entry e : PermissionCatalog.all()) {
      for (PermissionCatalog.Row r : e.rows()) {
        if (r.uriPattern().startsWith("/v1/insights/")) {
          assertThat(r.httpMethod()).as(r.uriPattern()).isEqualTo("GET");
          // a whole area, except the one deliberately narrow row (see theNarrowFacilityRow...)
          assertThat(r.uriPattern()).matches("/v1/insights/[a-z]+/\\*\\*|/v1/insights/facilities/\\*/compliance-summary");
        } else if (r.uriPattern().startsWith("/v1/protocol/")) {
          assertThat(List.of("GET", "POST")).contains(r.httpMethod()); // no edit or delete in this release
        } else {
          // the only admin-service row a custom role needs: its own profile. /admin/v1/** stays SUPER_ADMIN's.
          assertThat(r.httpMethod() + " " + r.uriPattern()).isEqualTo("GET /admin/v1/me");
        }
      }
    }
  }

  @Test
  void theProtocolsTabAlsoCarriesTheProfileRowTheAdminConsoleLoadsOnEveryPage() {
    PermissionCatalog.Entry e = PermissionCatalog.byKey("admin-protocols").orElseThrow();

    assertThat(e.rows()).extracting(r -> r.httpMethod() + " " + r.uriPattern())
        .containsExactly("GET /admin/v1/me", "GET /v1/protocol/protocol-definitions/**", "POST /v1/protocol/protocol-definitions/**");
  }

  @Test
  void theTracedAreasPerInsightsPage() {
    // From the code of cce-insights-ui (each page's API calls, components included); see docs/design-permission-catalog.md.
    assertThat(areas("dashboard")).containsExactly("dashboard", "deviations", "facilities");
    assertThat(areas("facilities")).containsExactly("dashboard", "facilities");
    assertThat(areas("compliance")).containsExactly("facilities/*/compliance-summary", "lookups", "protocols");
    assertThat(areas("deviations")).containsExactly("deviations", "lookups", "protocols");
    assertThat(areas("patients")).containsExactly("facilities/*/compliance-summary", "lookups", "patients", "protocols");
    assertThat(areas("events")).containsExactly("events", "lookups");
    assertThat(areas("ingestion")).containsExactly("ingestion");
    assertThat(areas("practitioners")).containsExactly("dashboard", "lookups", "practitioners");
    assertThat(areas("intelligence")).containsExactly("intelligence", "lookups", "protocols");
    assertThat(areas("exports")).containsExactly("exports");
  }

  @Test
  void theNarrowFacilityRowMatchesOneFacilitysComplianceSummaryAndNothingElseOfFacilities() {
    // The gateway matches with AntPathMatcher (gateway-service AuthorizationService), so test with the same class.
    org.springframework.util.AntPathMatcher gateway = new org.springframework.util.AntPathMatcher();
    String rule = "/v1/insights/facilities/*/compliance-summary";

    assertThat(gateway.match(rule, "/v1/insights/facilities/3f2c9a/compliance-summary")).isTrue();
    assertThat(gateway.match(rule, "/v1/insights/facilities/ranking")).isFalse();
    assertThat(gateway.match(rule, "/v1/insights/facilities/activity-summary")).isFalse();
    assertThat(gateway.match(rule, "/v1/insights/facilities/adoption")).isFalse();
    assertThat(gateway.match(rule, "/v1/insights/facilities/3f2c9a/compliance-summary/extra")).isFalse();
    assertThat(PermissionCatalog.byKey("compliance").orElseThrow().rows()).extracting(PermissionCatalog.Row::uriPattern).contains(rule);
  }

  @Test
  void compliance_andPatients_doNotCarryTheWholeFacilitiesArea() {
    for (String key : List.of("compliance", "patients")) {
      assertThat(PermissionCatalog.byKey(key).orElseThrow().rows())
          .extracting(PermissionCatalog.Row::uriPattern)
          .as(key)
          .doesNotContain("/v1/insights/facilities/**");
    }
  }

  @Test
  void whichScreensContainAnother_soTickingOneTicksTheOther_isPinned() {
    // The panel shows a screen as ticked when all its rows are present. So a screen whose rows are a subset of another's is ticked
    // by ticking that other one. These are the only such pairs; a new one must be a deliberate choice (see the design doc, section 3).
    Set<String> contained = new java.util.TreeSet<>();
    for (PermissionCatalog.Entry inner : PermissionCatalog.all()) {
      for (PermissionCatalog.Entry outer : PermissionCatalog.all()) {
        if (!inner.key().equals(outer.key()) && outer.rows().containsAll(inner.rows())) {
          contained.add(inner.key() + " in " + outer.key());
        }
      }
    }

    assertThat(contained).containsExactly("compliance in patients", "facilities in dashboard");
  }

  private static List<String> areas(String key) {
    return PermissionCatalog.byKey(key).orElseThrow().rows().stream()
        .map(r -> r.uriPattern().replace("/v1/insights/", "").replace("/**", ""))
        .sorted()
        .toList();
  }
}
