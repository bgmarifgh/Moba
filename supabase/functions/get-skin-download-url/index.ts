// Supabase Edge Function: get-skin-download-url
// Verifies package existence, package publication status, compatibility_status,
// and linked hero publication status (independent of skins.is_published), then
// issues a 5-minute signed URL from the private 'moba-skins' bucket.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2";

const corsHeaders: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers":
    "authorization, x-client-info, apikey, content-type, x-device-id",
};

const UUID_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

const SIGNED_URL_TTL_SECONDS = 300;

function jsonResponse(payload: Record<string, unknown>, status: number): Response {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      ...corsHeaders,
      "Content-Type": "application/json",
      "Cache-Control": "no-store",
    },
  });
}

interface HeroJoin {
  id: string;
  is_published: boolean;
}

interface SkinJoin {
  id: string;
  is_published: boolean;
  heroes: HeroJoin | HeroJoin[] | null;
}

interface SkinPackageRow {
  id: string;
  skin_id: string;
  storage_path: string;
  version: string;
  file_size: number;
  sha256_checksum: string;
  compatibility_status: string;
  publication_status?: string | null;
  is_published?: boolean | null;
  skins: SkinJoin | SkinJoin[] | null;
}

function isPackagePublished(pkg: SkinPackageRow): boolean {
  if (pkg.is_published === true) {
    return true;
  }
  return pkg.publication_status === "published";
}

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }

  if (req.method !== "POST") {
    return jsonResponse({ error: "Method not allowed. Use POST." }, 405);
  }

  try {
    // Automatically injected by Supabase Edge Runtime — never exposed to clients
    const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";

    if (!supabaseUrl || !serviceRoleKey) {
      return jsonResponse(
        { error: "Server configuration missing Supabase service credentials." },
        500,
      );
    }

    let body: { package_id?: unknown; skin_id?: unknown };
    try {
      body = await req.json();
    } catch {
      return jsonResponse({ error: "Invalid JSON request body." }, 400);
    }

    const packageId =
      typeof body.package_id === "string" ? body.package_id.trim() : "";
    const skinId =
      typeof body.skin_id === "string" ? body.skin_id.trim() : "";

    if (!packageId && !skinId) {
      return jsonResponse(
        { error: "package_id is required to authorize a download." },
        400,
      );
    }

    if (packageId && !UUID_REGEX.test(packageId)) {
      return jsonResponse({ error: "Invalid package_id format." }, 400);
    }

    if (skinId && !UUID_REGEX.test(skinId)) {
      return jsonResponse({ error: "Invalid skin_id format." }, 400);
    }

    const adminClient = createClient(supabaseUrl, serviceRoleKey, {
      auth: { persistSession: false, autoRefreshToken: false },
    });

    const baseSelect = "*, skins(id, is_published, heroes(id, is_published))";
    let pkg: SkinPackageRow | null = null;

    if (packageId) {
      const { data, error: pkgError } = await adminClient
        .from("skin_packages")
        .select(baseSelect)
        .eq("id", packageId)
        .maybeSingle();

      if (pkgError) {
        return jsonResponse(
          { error: `Failed to look up skin package: ${pkgError.message}` },
          500,
        );
      }
      pkg = data as SkinPackageRow | null;
    } else {
      const { data, error: pkgError } = await adminClient
        .from("skin_packages")
        .select(baseSelect)
        .eq("skin_id", skinId)
        .order("created_at", { ascending: false });

      if (pkgError) {
        return jsonResponse(
          { error: `Failed to look up skin package: ${pkgError.message}` },
          500,
        );
      }
      const rows = (data ?? []) as SkinPackageRow[];
      pkg =
        rows.find(
          (row) =>
            isPackagePublished(row) &&
            row.compatibility_status === "compatible",
        ) ??
        rows.find((row) => isPackagePublished(row)) ??
        rows[0] ??
        null;
    }

    if (!pkg) {
      return jsonResponse(
        { error: "Requested skin package was not found." },
        404,
      );
    }

    if (packageId && skinId && pkg.skin_id !== skinId) {
      return jsonResponse(
        { error: "package_id does not belong to the requested skin_id." },
        400,
      );
    }

    const skin = Array.isArray(pkg.skins) ? pkg.skins[0] : pkg.skins;
    const hero = skin
      ? Array.isArray(skin.heroes)
        ? skin.heroes[0]
        : skin.heroes
      : null;

    if (!skin) {
      return jsonResponse(
        { error: "Linked skin record was not found." },
        404,
      );
    }

    if (!hero || !hero.is_published) {
      return jsonResponse(
        { error: "The associated hero is not currently published." },
        403,
      );
    }

    if (!isPackagePublished(pkg)) {
      return jsonResponse(
        {
          error: `This package is not published (status: ${pkg.publication_status ?? "unpublished"}).`,
        },
        403,
      );
    }

    if (pkg.compatibility_status !== "compatible") {
      return jsonResponse(
        {
          error: `This package is marked '${pkg.compatibility_status}' and cannot be installed safely.`,
        },
        422,
      );
    }

    const cleanStoragePath = pkg.storage_path
      .trim()
      .replace(/^\/+/, "")
      .replace(/^moba-skins\//, "");

    if (!cleanStoragePath || cleanStoragePath.includes("..")) {
      return jsonResponse(
        { error: "Package storage path is invalid or missing." },
        422,
      );
    }

    const { data: signed, error: signError } = await adminClient.storage
      .from("moba-skins")
      .createSignedUrl(cleanStoragePath, SIGNED_URL_TTL_SECONDS);

    if (signError || !signed?.signedUrl) {
      return jsonResponse(
        {
          error:
            signError?.message ??
            "Failed to generate signed download URL from moba-skins bucket.",
        },
        500,
      );
    }

    return jsonResponse(
      {
        signed_url: signed.signedUrl,
        expires_in: SIGNED_URL_TTL_SECONDS,
        package_id: pkg.id,
        version: pkg.version,
        file_size: pkg.file_size,
        sha256_checksum: pkg.sha256_checksum,
      },
      200,
    );
  } catch (err) {
    return jsonResponse(
      {
        error:
          err instanceof Error ? err.message : "Unexpected server error.",
      },
      500,
    );
  }
});
