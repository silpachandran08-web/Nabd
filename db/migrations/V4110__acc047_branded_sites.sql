SET lock_timeout = '5s';
-- ACC-047: one branded booking page per clinic (owner settings). The public Edge reads it by slug through /internal/v1/sites/{slug}.
-- Public fields only: nothing here is patient data. status 'published' is what makes the slug resolve. domain_status 'verified' and
-- 'active' are set by infrastructure after DNS and managed TLS (not by the owner API): see the ACC-047 report (AC6 needs infra).
CREATE TABLE branded_sites (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id             uuid NOT NULL UNIQUE REFERENCES tenants(id),
  slug                  text NOT NULL CHECK (slug ~ '^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$'),
  custom_domain         text CHECK (custom_domain IS NULL OR custom_domain ~ '^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$'),
  domain_status         text NOT NULL DEFAULT 'none' CHECK (domain_status IN ('none', 'pending_dns', 'verified', 'active')),
  logo_url              text,
  theme                 jsonb NOT NULL DEFAULT '{}',
  intro_text            text,
  doctors_shown         uuid[] NOT NULL DEFAULT '{}',
  languages             text[] NOT NULL DEFAULT '{en}',
  allowed_embed_origins text[] NOT NULL DEFAULT '{}',
  status                text NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'published')),
  published_at          timestamptz,
  updated_by            uuid,
  updated_at            timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX branded_sites_slug_key ON branded_sites (slug);
CREATE UNIQUE INDEX branded_sites_domain_key ON branded_sites (lower(custom_domain)) WHERE custom_domain IS NOT NULL;
SELECT enforce_tenant_rls('branded_sites');

-- The public slug names a clinic before any tenant is known: this definer returns the tenant of a PUBLISHED slug and nothing else.
CREATE FUNCTION branded_site_tenant(p_slug text) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT tenant_id FROM branded_sites WHERE slug = p_slug AND status = 'published';
$$;
REVOKE ALL ON FUNCTION branded_site_tenant(text) FROM PUBLIC;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nabd_app') THEN
    GRANT EXECUTE ON FUNCTION branded_site_tenant(text) TO nabd_app;
  END IF;
END $$;
SELECT nabd_adopt_definer_functions();
