package org.openphc.cce.admin.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.openphc.cce.admin.entity.ApiPermission;
import org.openphc.cce.admin.repository.ApiPermissionRepository;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

/**
 * A role's <em>generated</em> gateway rows: the rows its ticked screens need (docs/architecture-overview.md §3.6), recognised by
 * the category {@code screen:<key>}. Works out what a set of screens changes in a role's rows and writes it. Only generated rows
 * are ever rewritten; any other row is an "other rule" and is kept unless the caller names it for removal.
 */
@Component
public class GeneratedRows {

  /** A rule named by method and path (what the audit row and the plan list). */
  public record RowRef(String httpMethod, String uriPattern) {}

  /** What a save changes: rows to delete, rows to insert or re-mark, and the same as method/path pairs for the audit row. */
  public record Plan(List<ApiPermission> delete, List<ApiPermission> save, List<RowRef> added, List<RowRef> removed) {}

  /** Matches a rule against a path as the gateway does. */
  private static final AntPathMatcher PATHS = new AntPathMatcher();

  private final ApiPermissionRepository repository;

  public GeneratedRows(ApiPermissionRepository repository) {
    this.repository = repository;
  }

  public static boolean isGenerated(ApiPermission row) {
    String category = row.getResourceCategory();
    return category != null && category.startsWith(ScreenCatalog.CATEGORY_PREFIX);
  }

  /** True when the role has generated rows and they are not exactly what its screens need (a row missing, or one nobody needs). */
  public static boolean outOfStep(Collection<String> screenKeys, Collection<ApiPermission> rows) {
    Set<String> generated = new LinkedHashSet<>();
    rows.stream().filter(GeneratedRows::isGenerated).forEach(r -> generated.add(ScreenCatalog.key(r.getHttpMethod(), r.getUriPattern())));
    if (generated.isEmpty()) {
      return false;
    }
    Set<String> needed = new LinkedHashSet<>();
    ScreenCatalog.neededRows(screenKeys).forEach(n -> needed.add(n.row().key()));
    return !generated.equals(needed);
  }

  /**
   * The ticked screens whose rows the role does not fully have, in catalog order. A needed row counts as present when the role has it as a
   * generated row, or when any of its rows for the same method covers it (matched as the gateway matches, so a typed
   * {@code GET /v1/protocol/protocol-definitions/**} covers the Protocols view rows). A role made before screens existed that already
   * holds covering rules therefore is not reported; a save still writes the exact rows.
   */
  public static List<String> incomplete(Collection<String> screenKeys, Collection<ApiPermission> rows) {
    Set<String> generated = new LinkedHashSet<>();
    rows.stream().filter(GeneratedRows::isGenerated).forEach(r -> generated.add(ScreenCatalog.key(r.getHttpMethod(), r.getUriPattern())));
    List<String> result = new ArrayList<>();
    for (ScreenCatalog.Screen screen : ScreenCatalog.all()) {
      if (screenKeys.contains(screen.key())
          && !screen.rows().isEmpty()
          && !ScreenCatalog.rowsOf(screen).stream().allMatch(r -> generated.contains(r.key()) || covered(r, rows))) {
        result.add(screen.key());
      }
    }
    return result;
  }

  /** True when one of the role's rows, for the same HTTP method, matches the needed row's path. */
  private static boolean covered(ScreenCatalog.Row needed, Collection<ApiPermission> rows) {
    return rows.stream()
        .anyMatch(
            r -> r.getHttpMethod().equalsIgnoreCase(needed.method())
                && r.getUriPattern() != null
                && PATHS.match(r.getUriPattern(), needed.uriPattern()));
  }

  /**
   * Works out the change that makes the role's generated rows match {@code screenKeys}: adds the rows missing, deletes generated
   * rows nobody needs, adopts a typed row equal to a needed one (its category is set), and deletes the "other" rows named in
   * {@code removeKeys} (method + " " + path) that no screen needs. Nothing is written.
   */
  public Plan plan(String roleName, Collection<String> screenKeys, List<ApiPermission> existing, Set<String> removeKeys) {
    Map<String, ScreenCatalog.Needed> needed = new LinkedHashMap<>();
    ScreenCatalog.neededRows(screenKeys).forEach(n -> needed.put(n.row().key(), n));
    Map<String, ApiPermission> byKey = new LinkedHashMap<>();
    existing.forEach(r -> byKey.putIfAbsent(ScreenCatalog.key(r.getHttpMethod(), r.getUriPattern()), r));

    List<ApiPermission> delete = new ArrayList<>();
    List<ApiPermission> save = new ArrayList<>();
    List<RowRef> added = new ArrayList<>();
    List<RowRef> removed = new ArrayList<>();
    for (ApiPermission row : existing) {
      String key = ScreenCatalog.key(row.getHttpMethod(), row.getUriPattern());
      boolean stale = isGenerated(row) ? !needed.containsKey(key) : !needed.containsKey(key) && removeKeys.contains(key);
      if (stale) {
        delete.add(row);
        removed.add(new RowRef(row.getHttpMethod(), row.getUriPattern()));
      }
    }
    for (ScreenCatalog.Needed n : needed.values()) {
      ApiPermission row = byKey.get(n.row().key());
      if (row == null) {
        row = new ApiPermission();
        row.setPermissionName(roleName);
        row.setHttpMethod(n.row().method());
        row.setUriPattern(n.row().uriPattern());
        row.setDescription(n.row().description());
        row.setResourceCategory(n.category());
        save.add(row);
        added.add(new RowRef(n.row().method(), n.row().uriPattern()));
      } else if (!n.category().equals(row.getResourceCategory())) {
        row.setResourceCategory(n.category()); // adopted, or its first owner changed
        save.add(row);
      }
    }
    return new Plan(delete, save, added, removed);
  }

  /** Writes a plan and flushes, so a database error surfaces before anything else is done. */
  public void apply(Plan plan) {
    repository.deleteAll(plan.delete());
    repository.saveAll(plan.save());
    repository.flush();
  }
}
