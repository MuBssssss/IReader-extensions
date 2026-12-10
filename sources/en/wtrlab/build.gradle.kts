listOf("en").map { lang ->
    Extension(
        name = "WTR-LAB",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from WTR-LAB. Email magic-link sign-in is optional.",
        // The catalog includes Adult and Smut genres.
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
