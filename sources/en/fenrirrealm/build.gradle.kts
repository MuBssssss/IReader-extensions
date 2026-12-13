listOf("en").map { lang ->
    Extension(
        name = "FenrirRealm",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from Fenrir Realm",
        // The catalog exposes Adult, Ecchi, and Smut genres.
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
