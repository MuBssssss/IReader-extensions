listOf("en").map { lang ->
    Extension(
        name = "Atsumaru",
        versionCode = 1,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from Atsumaru",
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
