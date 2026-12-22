package org.openphc.cce.admin.client;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Everything this service needs from Keycloak's Admin API. An interface so the service layer can be
 * tested with a fake and no running Keycloak. Every method throws
 * {@link org.openphc.cce.admin.exception.KeycloakErrorException} when Keycloak is unreachable, times
 * out, or answers unexpectedly — a timeout is AMBIGUOUS (Keycloak may have acted anyway).
 */
public interface KeycloakGateway {

  /** The most users (or members of a role) one read returns; Home and the Users list note when it is reached. */
  int READ_LIMIT = 1000;

  /** Deletes this one role from the configured pocket (a missing role is ignored). */
  void deleteRole(String roleName);

  /**
   * @return the new Keycloak user id
   * @throws KeycloakUserExistsException on a definitive duplicate username/email
   */
  String createUser(KeycloakUserSpec spec);

  /**
   * Gives the user these roles by adding them to each role's group (the group maps the role in the configured pocket). A missing
   * group is made first. Adding a user who is already in the group changes nothing.
   */
  void assignRoles(String keycloakUserId, Collection<String> roleNames);

  /**
   * Looks a user up by USERNAME — the one identifier that never changes (no keycloak_id is stored
   * locally, and email is editable). Throws KeycloakErrorException if Keycloak has no such user.
   */
  String findUserId(String username);

  /**
   * Overwrites the profile fields (and the email-verified flag, unless null).
   *
   * @return the profile as it was BEFORE the change, so the caller can restore it exactly
   */
  KeycloakUserProfile updateUser(String keycloakUserId, KeycloakUserProfile profile);

  /** Enables or disables the account (a disabled account cannot log in or refresh). */
  void setEnabled(String keycloakUserId, boolean enabled);

  /**
   * Takes these roles away: removes the user from each role's group, and removes a role they hold directly in the configured
   * pocket (a name the user doesn't hold is ignored).
   */
  void removeRoles(String keycloakUserId, Collection<String> roleNames);

  /** Removes only a role mapped straight onto the user (not through a group): used when a direct holder is moved into the group. */
  void removeDirectRoles(String keycloakUserId, Collection<String> roleNames);

  /** Merges these attributes into the user (a null value removes that attribute); every other attribute is kept. */
  void setAttributes(String keycloakUserId, java.util.Map<String, String> attributes);

  /** One person by Keycloak id, or empty. */
  java.util.Optional<KeycloakUser> getUser(String keycloakUserId);

  /** Everyone in the realm (up to 1000), in one call. */
  List<KeycloakUser> listUsers();

  /** The roles this person holds in the configured pocket, including those their groups give. */
  List<String> rolesOf(String keycloakUserId);

  /** The Keycloak ids of everyone holding this role: the members of its group and anyone who holds it directly (empty if the role does not exist). */
  List<String> usersInRole(String roleName);

  /** The Keycloak ids of the users who hold this role directly, not through its group. */
  List<String> directHoldersOf(String roleName);

  /** Deletes the account — used to undo a half-created user. */
  void deleteUser(String keycloakUserId);

  /** When the user's current password was set, if they have one. */
  java.util.Optional<java.time.Instant> passwordCreatedAt(String keycloakUserId);

  /** Ends every session of the user, so already-issued refresh tokens stop working at once. */
  void logoutUser(String keycloakUserId);

  /** Sends ONE email carrying all the given required actions, valid for {@code lifespanSeconds}. */
  void sendActionsEmail(String keycloakUserId, List<String> actions, long lifespanSeconds);

  // Roles of the configured pocket. Each console role has a group of the same name that maps the role, holds its members and carries
  // its menus as the attributes cce_insights_menus / cce_admin_menus (docs/architecture-overview.md §3.3).

  /**
   * Every role of the configured pocket, with its description and attributes (the console roles are the flagged ones). The
   * attributes of the role's group are added to {@link KeycloakRole#values}, so a role's menus come with it.
   */
  List<KeycloakRole> listRoles();

  /** One role of the pocket with its description, attributes and group attributes, or empty if there is none by that name. */
  java.util.Optional<KeycloakRole> findRole(String roleName);

  /**
   * Creates the role, or updates the existing one: description set, and attributes merged (a null value removes that
   * attribute, any other attribute of the role is left alone). Returns the role as saved.
   */
  KeycloakRole saveRole(String roleName, String description, Map<String, String> attributes);

  /** Makes sure the role has its group: creates a group of the same name if missing and maps the role onto it. Safe to repeat. */
  void ensureRoleGroup(String roleName);

  /**
   * Gives the role's group exactly these multi-valued attributes (an empty list removes one). The group is made first if
   * missing. Every other attribute of the group is kept.
   */
  void setGroupAttributeValues(String roleName, Map<String, List<String>> attributes);
}
