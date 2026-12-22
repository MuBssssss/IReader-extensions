listOf("en").map { lang ->
    Extension(
        name = "Chikari",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Search, browse, and read English novels from Chikari",
        // Kototoro maps source-level nsfw to ContentType.HENTAI_NOVEL for every title;
        // keep false and surface explicit site-provided adult flags as per-novel "Adult" detail tags.
        nsfw = false,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
