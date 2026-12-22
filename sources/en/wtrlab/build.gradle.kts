listOf("en").map { lang ->
    Extension(
        name = "WTR-LAB",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from WTR-LAB",
        // Kototoro maps source-level nsfw to ContentType.HENTAI_NOVEL for every title;
        // keep false and preserve the site's explicit "Adult" genre tag when present.
        nsfw = false,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
