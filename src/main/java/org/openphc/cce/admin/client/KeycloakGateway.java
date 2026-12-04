package org.openphc.cce.admin.client;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Everything this service needs from Keycloak's Admin API. An interface so the service layer can be
 * tested with a fake and no running Keycloak. Every method throws
 * {@link org.openphc.cce.admin.exception.SyncFailedException} when Keycloak is unreachable, times
 * out, or answers unexpectedly — a timeout is AMBIGUOUS (Keycloak may have acted anyway).
 */
public interface KeycloakGateway {

  /** The most people {@link #listUsers()} and the most members {@link #usersInRole} return: one call each, no paging. */
  int READ_LIMIT = 1000;

  /** Creates the role in the configured pocket if it is missing, or updates its description. Never deletes anything else. */
  void ensureRole(String roleName, String description);

  /** Deletes this one role from the configured pocket (a missing role is ignored). */
  void deleteRole(String roleName);

  /**
   * @return the new Keycloak user id
   * @throws KeycloakUserExistsException on a definitive duplicate username/email
   */
  String createUser(KeycloakUserSpec spec);

  /** Assigns these roles, in the configured pocket. */
  void assignRoles(String keycloakUserId, Collection<String> roleNames);

  /**
   * Looks a user up by USERNAME — the one identifier that never changes (no keycloak_id is stored
   * locally, and email is editable). Throws SyncFailedException if Keycloak has no such user.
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

  /** Removes exactly these roles, in the configured pocket (a name the user doesn't hold is ignored). */
  void removeRoles(String keycloakUserId, Collection<String> roleNames);

  /** Merges these attributes into the user (a null value removes that attribute); every other attribute is kept. */
  void setAttributes(String keycloakUserId, java.util.Map<String, String> attributes);

  /** One person by Keycloak id, or empty. */
  java.util.Optional<KeycloakUser> getUser(String keycloakUserId);

  /** Everyone in the realm (up to {@link #READ_LIMIT}), in one call. */
  List<KeycloakUser> listUsers();

  /** The roles this person holds in the configured pocket. */
  List<String> rolesOf(String keycloakUserId);

  /** The Keycloak ids of everyone holding this role in the configured pocket (empty if the role does not exist). */
  List<String> usersInRole(String roleName);

  /** Deletes the account — used to undo a half-created user. */
  void deleteUser(String keycloakUserId);

  /** When the user's current password was set, if they have one. */
  java.util.Optional<java.time.Instant> passwordCreatedAt(String keycloakUserId);

  /** Ends every session of the user, so already-issued refresh tokens stop working at once. */
  void logoutUser(String keycloakUserId);

  /** Sends ONE email carrying all the given required actions, valid for {@code lifespanSeconds}. */
  void sendActionsEmail(String keycloakUserId, List<String> actions, long lifespanSeconds);

  /** The realm's email server and brute-force settings (needs the service account's {@code view-realm} role). */
  RealmSettings realmSettings();

  // Menus (docs/design-keycloak-menus.md): a page is a client role on its console's client; a console role (in the configured
  // pocket) CONTAINS the menu roles it may see, so Keycloak adds them to the token by itself.

  /** Every role of the configured pocket, with its description and attributes (the console roles are the flagged ones). */
  List<KeycloakRole> listRoles();

  /** One role of the pocket with its description and attributes, or empty if there is none by that name. */
  java.util.Optional<KeycloakRole> findRole(String roleName);

  /**
   * Creates the role, or updates the existing one: description set, and attributes merged (a null value removes that
   * attribute, any other attribute of the role is left alone). Returns the role as saved.
   */
  KeycloakRole saveRole(String roleName, String description, Map<String, String> attributes);

  /** Creates this client role on {@code clientId} if it is missing (its description is set on creation only). */
  void ensureClientRole(String clientId, String roleName, String description);

  /** The names of {@code clientId}'s roles that the console role {@code roleName} contains (empty if the role does not exist). */
  List<String> clientRoleComposites(String roleName, String clientId);

  /** Makes the console role {@code roleName} contain these roles of {@code clientId} (ones it already contains are ignored). */
  void addClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames);

  /** Makes the console role {@code roleName} stop containing these roles of {@code clientId} (others are untouched). */
  void removeClientRoleComposites(String roleName, String clientId, Collection<String> clientRoleNames);
}
