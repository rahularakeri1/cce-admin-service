-- The gateway rules SUPER_ADMIN needs: the whole admin console and protocol management.
-- api_permissions belongs to the gateway (its own migration creates it); this only adds rows, and skips any that exist.
INSERT INTO api_permissions (permission_name, http_method, uri_pattern, description, resource_category)
SELECT 'SUPER_ADMIN', v.http_method, v.uri_pattern, v.description, v.resource_category
FROM (VALUES
    ('GET',    '/admin/v1/me',                          'Admin console: current user profile',                        'Admin'),
    ('GET',    '/admin/v1/**',                          'Admin console: read access',                                 'Admin'),
    ('POST',   '/admin/v1/**',                          'Admin console: create access',                               'Admin'),
    ('PUT',    '/admin/v1/**',                          'Admin console: update access',                               'Admin'),
    ('PATCH',  '/admin/v1/**',                          'Admin console: partial update access',                       'Admin'),
    ('DELETE', '/admin/v1/**',                          'Admin console: delete access',                               'Admin'),
    ('GET',    '/v1/protocol/protocol-definitions/**',  'Protocol management: list and view protocol definitions',     'Protocol'),
    ('POST',   '/v1/protocol/protocol-definitions/**',  'Protocol management: upload and retire protocol definitions', 'Protocol')
) AS v (http_method, uri_pattern, description, resource_category)
WHERE NOT EXISTS (
    SELECT 1 FROM api_permissions p
    WHERE p.permission_name = 'SUPER_ADMIN' AND p.http_method = v.http_method AND p.uri_pattern = v.uri_pattern
);
