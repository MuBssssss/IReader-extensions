listOf("en").map { lang ->
    Extension(
        name = "WeTriedTLS",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from We Tried TLS",
        // Kototoro maps source-level nsfw to ContentType.HENTAI_NOVEL for every title;
        // keep false (the catalog API's adult=true flag was a no-op and has been removed).
        nsfw = false,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
