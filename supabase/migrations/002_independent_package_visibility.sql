-- ============================================================================
-- bgminject — Independent Skin Package Visibility Migration
-- Ensures skin_packages publication controls package visibility & downloads
-- independently of public.skins.is_published, without mutating skin rows,
-- deleting/recreating packages, or adding new tables/buckets.
-- Safe to run in Supabase Dashboard -> SQL Editor (idempotent)
-- ============================================================================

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

notify pgrst, 'reload schema';
