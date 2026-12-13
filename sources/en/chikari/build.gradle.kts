listOf("en").map { lang ->
    Extension(
        name = "Chikari",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Search, browse, and read English novels from Chikari",
        // The catalog includes Ecchi and Mature genres (mixed-content source).
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
