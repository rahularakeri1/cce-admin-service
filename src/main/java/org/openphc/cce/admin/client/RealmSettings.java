package org.openphc.cce.admin.client;

/**
 * The two realm settings the Home dashboard reports (docs/api-reference.md § Home dashboard).
 *
 * @param emailConfigured the realm has an email server ({@code smtpServer.host}); without one Keycloak cannot send invitation or
 *     password-reset emails
 * @param bruteForceProtected the realm locks accounts after repeated wrong passwords ({@code bruteForceProtected})
 */
public record RealmSettings(boolean emailConfigured, boolean bruteForceProtected) {}
