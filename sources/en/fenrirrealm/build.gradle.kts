listOf("en").map { lang ->
    Extension(
        name = "FenrirRealm",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from Fenrir Realm",
        // Kototoro maps source-level nsfw to ContentType.HENTAI_NOVEL for every title;
        // keep false and surface explicit site-provided adult ratings/genres as per-novel "Adult" detail tags.
        nsfw = false,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
