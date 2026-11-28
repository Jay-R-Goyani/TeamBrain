-- Tenants, users and groups.
--
-- Every tenant-owned table carries tenant_id, and references between tenant-owned rows use
-- composite (id, tenant_id) foreign keys so a row can never point at another tenant's data.

CREATE TABLE tenant (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug       text NOT NULL,
    name       text NOT NULL,
    status     text NOT NULL DEFAULT 'active',
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT tenant_slug_uk UNIQUE (slug),
    CONSTRAINT tenant_slug_format CHECK (slug ~ '^[a-z0-9][a-z0-9-]{1,62}$'),
    CONSTRAINT tenant_status_ck CHECK (status IN ('active', 'suspended'))
);

CREATE TABLE app_user (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    uuid NOT NULL REFERENCES tenant (id),
    -- subject ("sub") at the identity provider; null until the user is linked
    idp_subject  text,
    email        text NOT NULL,
    display_name text NOT NULL,
    status       text NOT NULL DEFAULT 'active',
    -- profile details that don't drive behaviour (title, department, ...)
    attributes   jsonb NOT NULL DEFAULT '{}',
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT app_user_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT app_user_status_ck CHECK (status IN ('active', 'disabled')),
    CONSTRAINT app_user_email_lower_ck CHECK (email = lower(email))
);
-- Email is unique within a tenant only; the same address may exist in two tenants.
CREATE UNIQUE INDEX app_user_tenant_email_uk ON app_user (tenant_id, email);
CREATE UNIQUE INDEX app_user_tenant_subject_uk ON app_user (tenant_id, idp_subject) WHERE idp_subject IS NOT NULL;

CREATE TABLE user_group (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenant (id),
    -- stable key used in ACL principals (g:<tenant>:<group_key>)
    group_key       text NOT NULL,
    -- id of the group in the source/IdP, if any
    external_id     text,
    name            text NOT NULL,
    -- organisational parent (tree). Members of a child count as members of the parent.
    parent_group_id uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT user_group_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT user_group_tenant_key_uk UNIQUE (tenant_id, group_key),
    CONSTRAINT user_group_key_format CHECK (group_key ~ '^[a-z0-9][a-z0-9._-]*$'),
    CONSTRAINT user_group_not_own_parent CHECK (parent_group_id IS NULL OR parent_group_id <> id),
    CONSTRAINT user_group_parent_fk FOREIGN KEY (parent_group_id, tenant_id)
        REFERENCES user_group (id, tenant_id)
);
CREATE INDEX user_group_parent_idx ON user_group (parent_group_id);

-- Direct membership edges. A member is either a user or another group (for sources such as
-- Google Groups where nesting isn't a tree). Effective membership = these edges plus the
-- parent_group_id tree, expanded transitively (done in the permissions milestone).
CREATE TABLE group_member (
    tenant_id       uuid NOT NULL,
    group_id        uuid NOT NULL,
    member_user_id  uuid,
    member_group_id uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT group_member_one_member CHECK (num_nonnulls(member_user_id, member_group_id) = 1),
    CONSTRAINT group_member_not_self CHECK (member_group_id IS NULL OR member_group_id <> group_id),
    CONSTRAINT group_member_group_fk FOREIGN KEY (group_id, tenant_id)
        REFERENCES user_group (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT group_member_user_fk FOREIGN KEY (member_user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT group_member_subgroup_fk FOREIGN KEY (member_group_id, tenant_id)
        REFERENCES user_group (id, tenant_id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX group_member_user_uk ON group_member (group_id, member_user_id) WHERE member_user_id IS NOT NULL;
CREATE UNIQUE INDEX group_member_group_uk ON group_member (group_id, member_group_id) WHERE member_group_id IS NOT NULL;
-- "which groups is this user / group directly in"
CREATE INDEX group_member_by_user_idx ON group_member (tenant_id, member_user_id) WHERE member_user_id IS NOT NULL;
CREATE INDEX group_member_by_group_idx ON group_member (tenant_id, member_group_id) WHERE member_group_id IS NOT NULL;
