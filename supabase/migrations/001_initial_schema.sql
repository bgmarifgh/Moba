-- ============================================================================
-- bgminject — Complete Executable Supabase PostgreSQL Schema & Storage Migration
-- Target Game Package: com.mobiin.gp
-- Safe to run in Supabase Dashboard -> SQL Editor (idempotent)
-- ============================================================================

create extension if not exists "pgcrypto";

-- ----------------------------------------------------------------------------
-- 1. Shared Trigger Function for updated_at
-- ----------------------------------------------------------------------------

create or replace function public.set_updated_at()
returns trigger
language plpgsql
as $$
begin
    new.updated_at = now();
    return new;
end;
$$;

-- ----------------------------------------------------------------------------
-- 2. Core Catalogue Tables
-- ----------------------------------------------------------------------------

create table if not exists public.heroes (
    id uuid primary key default gen_random_uuid(),
    slug text not null unique,
    name text not null,
    title text,
    portrait_path text,
    splash_path text,
    is_published boolean not null default false,
    sort_order integer not null default 0,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_heroes_published_sort_name
    on public.heroes (is_published, sort_order, name);

drop trigger if exists trg_heroes_updated_at on public.heroes;
create trigger trg_heroes_updated_at
    before update on public.heroes
    for each row
    execute function public.set_updated_at();

create table if not exists public.hero_roles (
    id uuid primary key default gen_random_uuid(),
    hero_id uuid not null references public.heroes(id) on delete cascade,
    role text not null check (
        role in ('Fighter', 'Mage', 'Tank', 'Assassin', 'Marksman', 'Support')
    ),
    created_at timestamptz not null default now(),
    unique (hero_id, role)
);

create index if not exists idx_hero_roles_role on public.hero_roles (role);
create index if not exists idx_hero_roles_hero_id on public.hero_roles (hero_id);

create table if not exists public.skins (
    id uuid primary key default gen_random_uuid(),
    hero_id uuid not null references public.heroes(id) on delete cascade,
    name text not null,
    rarity text not null default 'Standard',
    artwork_path text,
    is_featured boolean not null default false,
    install_count bigint not null default 0 check (install_count >= 0),
    is_published boolean not null default false,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_skins_hero_published_created
    on public.skins (hero_id, is_published, created_at desc);
create index if not exists idx_skins_popular
    on public.skins (is_published, install_count desc);
create index if not exists idx_skins_featured
    on public.skins (is_published, is_featured, created_at desc);

drop trigger if exists trg_skins_updated_at on public.skins;
create trigger trg_skins_updated_at
    before update on public.skins
    for each row
    execute function public.set_updated_at();

create table if not exists public.skin_packages (
    id uuid primary key default gen_random_uuid(),
    skin_id uuid not null references public.skins(id) on delete cascade,
    storage_path text not null,
    version text not null,
    file_size bigint not null check (file_size >= 0),
    sha256_checksum text not null check (char_length(sha256_checksum) = 64),
    compatibility_status text not null default 'compatible' check (
        compatibility_status in ('compatible', 'outdated', 'incompatible', 'testing')
    ),
    publication_status text not null default 'draft' check (
        publication_status in ('published', 'draft', 'archived', 'disabled')
    ),
    game_version text,
    release_notes text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_skin_packages_skin_status_created
    on public.skin_packages (skin_id, publication_status, compatibility_status, created_at desc);

drop trigger if exists trg_skin_packages_updated_at on public.skin_packages;
create trigger trg_skin_packages_updated_at
    before update on public.skin_packages
    for each row
    execute function public.set_updated_at();

-- ----------------------------------------------------------------------------
-- 3. Installation History & Real Popularity Trigger
-- ----------------------------------------------------------------------------

create table if not exists public.installation_history (
    id uuid primary key default gen_random_uuid(),
    device_id text not null check (char_length(device_id) between 8 and 128),
    user_id uuid references auth.users(id) on delete set null,
    hero_id uuid references public.heroes(id) on delete set null,
    skin_id uuid references public.skins(id) on delete set null,
    package_id uuid references public.skin_packages(id) on delete set null,
    package_version text not null,
    result text not null check (result in ('success', 'failed', 'cancelled', 'restored')),
    error_details text,
    installed_at timestamptz not null default now()
);

create index if not exists idx_installation_history_device_time
    on public.installation_history (device_id, installed_at desc);
create index if not exists idx_installation_history_skin_result
    on public.installation_history (skin_id, result);

create or replace function public.increment_skin_install_count()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
    if new.result = 'success' and new.skin_id is not null then
        update public.skins
        set install_count = install_count + 1,
            updated_at = now()
        where id = new.skin_id;
    end if;
    return new;
end;
$$;

drop trigger if exists trg_increment_skin_install_count on public.installation_history;
create trigger trg_increment_skin_install_count
    after insert on public.installation_history
    for each row
    execute function public.increment_skin_install_count();

-- ----------------------------------------------------------------------------
-- 4. App Settings & Promotional Banners
-- ----------------------------------------------------------------------------

create table if not exists public.app_settings (
    key text primary key,
    value jsonb not null default '{}'::jsonb,
    is_public boolean not null default true,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create index if not exists idx_app_settings_public
    on public.app_settings (is_public);

drop trigger if exists trg_app_settings_updated_at on public.app_settings;
create trigger trg_app_settings_updated_at
    before update on public.app_settings
    for each row
    execute function public.set_updated_at();

insert into public.app_settings (key, value, is_public)
values
    ('target_game_package', '"com.mobiin.gp"'::jsonb, true),
    ('promotional_banners', '[]'::jsonb, true),
    ('maintenance_mode', '{"enabled": false, "message": ""}'::jsonb, true)
on conflict (key) do nothing;

-- ----------------------------------------------------------------------------
-- 5. Schema Privileges (Public Read + Device Telemetry Insert Only)
-- Admin writes are restricted to the separate admin website / service_role.
-- ----------------------------------------------------------------------------

grant usage on schema public to anon, authenticated;

revoke all on public.heroes from anon, authenticated;
revoke all on public.hero_roles from anon, authenticated;
revoke all on public.skins from anon, authenticated;
revoke all on public.skin_packages from anon, authenticated;
revoke all on public.app_settings from anon, authenticated;
revoke all on public.installation_history from anon, authenticated;

grant select on public.heroes to anon, authenticated;
grant select on public.hero_roles to anon, authenticated;
grant select on public.skins to anon, authenticated;
grant select on public.skin_packages to anon, authenticated;
grant select on public.app_settings to anon, authenticated;
grant select, insert on public.installation_history to anon, authenticated;

-- ----------------------------------------------------------------------------
-- 6. Row Level Security (RLS)
-- ----------------------------------------------------------------------------

alter table public.heroes enable row level security;
alter table public.hero_roles enable row level security;
alter table public.skins enable row level security;
alter table public.skin_packages enable row level security;
alter table public.installation_history enable row level security;
alter table public.app_settings enable row level security;

drop policy if exists "Public read published heroes" on public.heroes;
create policy "Public read published heroes"
    on public.heroes for select
    to anon, authenticated
    using (is_published = true);

drop policy if exists "Public read hero roles for published heroes" on public.hero_roles;
create policy "Public read hero roles for published heroes"
    on public.hero_roles for select
    to anon, authenticated
    using (
        exists (
            select 1 from public.heroes h
            where h.id = hero_roles.hero_id and h.is_published = true
        )
    );

drop policy if exists "Public read published skins" on public.skins;
create policy "Public read published skins"
    on public.skins for select
    to anon, authenticated
    using (
        exists (
            select 1 from public.heroes h
            where h.id = skins.hero_id and h.is_published = true
        )
        and (
            is_published = true
            or exists (
                select 1 from public.skin_packages sp
                where sp.skin_id = skins.id
                  and (
                      coalesce(to_jsonb(sp) ->> 'publication_status', '') = 'published'
                      or coalesce((to_jsonb(sp) ->> 'is_published')::boolean, false) = true
                  )
            )
        )
    );

drop policy if exists "Public read published skin packages metadata" on public.skin_packages;
create policy "Public read published skin packages metadata"
    on public.skin_packages for select
    to anon, authenticated
    using (
        (
            coalesce(to_jsonb(skin_packages) ->> 'publication_status', '') = 'published'
            or coalesce((to_jsonb(skin_packages) ->> 'is_published')::boolean, false) = true
        )
        and exists (
            select 1 from public.skins s
            join public.heroes h on h.id = s.hero_id
            where s.id = skin_packages.skin_id
              and h.is_published = true
        )
    );

drop policy if exists "Public read public app settings" on public.app_settings;
create policy "Public read public app settings"
    on public.app_settings for select
    to anon, authenticated
    using (is_public = true);

drop policy if exists "Clients insert installation history" on public.installation_history;
create policy "Clients insert installation history"
    on public.installation_history for insert
    to anon, authenticated
    with check (char_length(device_id) between 8 and 128);

drop policy if exists "Clients read own device installation history" on public.installation_history;
create policy "Clients read own device installation history"
    on public.installation_history for select
    to anon, authenticated
    using (
        device_id = coalesce(
            current_setting('request.headers', true)::jsonb ->> 'x-device-id',
            ''
        )
        or (auth.uid() is not null and user_id = auth.uid())
    );

-- ----------------------------------------------------------------------------
-- 7. Storage Buckets & Policies
-- ----------------------------------------------------------------------------

insert into storage.buckets (id, name, public)
values
    ('hero-assets', 'hero-assets', true),
    ('skin-artwork', 'skin-artwork', true),
    ('moba-skins', 'moba-skins', false)
on conflict (id) do update set public = excluded.public;

drop policy if exists "Public read hero-assets" on storage.objects;
create policy "Public read hero-assets"
    on storage.objects for select
    to anon, authenticated
    using (bucket_id = 'hero-assets');

drop policy if exists "Public read skin-artwork" on storage.objects;
create policy "Public read skin-artwork"
    on storage.objects for select
    to anon, authenticated
    using (bucket_id = 'skin-artwork');

-- Note: 'moba-skins' has NO public read/write policy.
-- Private ZIP downloads are issued only via the server-side
-- 'get-skin-download-url' Edge Function after checking publication & compatibility.

-- ----------------------------------------------------------------------------
-- 8. Refresh PostgREST Schema Cache & Verify All Tables Exist
-- ----------------------------------------------------------------------------

notify pgrst, 'reload schema';

select table_name
from information_schema.tables
where table_schema = 'public'
  and table_name in (
      'app_settings',
      'heroes',
      'hero_roles',
      'skins',
      'skin_packages',
      'installation_history'
  )
order by table_name;
