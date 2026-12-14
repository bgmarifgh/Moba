package com.example.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
object HomeRoute

@Serializable
data class HeroesRoute(val initialRole: String? = null)

@Serializable
data class HeroDetailRoute(val heroId: String)

@Serializable
object MySkinsRoute

@Serializable
object HistoryRoute

@Serializable
object SettingsRoute
