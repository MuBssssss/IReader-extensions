listOf("en").map { lang ->
    Extension(
        name = "WTR-LAB",
        versionCode = 1,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from WTR-LAB. Email magic-link sign-in is optional.",
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
