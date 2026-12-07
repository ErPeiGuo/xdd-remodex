package com.remodex.mobile.ui.navigation

import com.remodex.mobile.ui.theme.RemodexPageMotion
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.remodex.mobile.AppContainer
import com.remodex.mobile.core.config.FeatureFlags
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.remodex.mobile.ui.turn.LocalComposerFocusTransfer
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.remodex.mobile.data.CodexRepository
import com.remodex.mobile.ui.about.AboutScreen
import com.remodex.mobile.ui.about.WhatsNewScreen
import com.remodex.mobile.ui.draft.NewChatDraftRoute
import com.remodex.mobile.ui.draft.NewChatDraftScreen
import com.remodex.mobile.ui.draft.NewChatDraftSource
import com.remodex.mobile.ui.home.RootReconnectUiState
import com.remodex.mobile.ui.home.HomeMainContent
import com.remodex.mobile.ui.archived.ArchivedChatsScreen
import com.remodex.mobile.ui.beta.TesterHqScreen
import com.remodex.mobile.ui.mydevices.MyDevicesScreen
import com.remodex.mobile.ui.settings.rememberSettingsProfiles
import com.remodex.mobile.ui.settings.SettingsScreen
import com.remodex.mobile.terminal.TerminalRoute

@Composable
fun AppNavHost(
    navController: NavHostController,
    repository: CodexRepository,
    reconnectUiState: RootReconnectUiState = RootReconnectUiState(),
    onReconnectSavedPairing: () -> Unit = {},
    onWakeSavedComputer: () -> Unit = {},
    onOpenPairingScanner: () -> Unit = {},
    onOpenPairingCode: () -> Unit = {},
    onGitContextChanged: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val settingsProfiles by androidx.compose.runtime.rememberUpdatedState(rememberSettingsProfiles(repository))
    com.remodex.mobile.ui.settings.GlobalAuthRefreshAlerts(repository)
    NavHost(
        navController = navController,
        startDestination = AppRoutes.Home,
        enterTransition = { RemodexPageMotion.enter(back = false, direction) },
        exitTransition = { RemodexPageMotion.exit(back = false, direction) },
        popEnterTransition = { RemodexPageMotion.enter(back = true, direction) },
        popExitTransition = { RemodexPageMotion.exit(back = true, direction) },
        modifier = modifier,
    ) {
        composable(AppRoutes.Home) { entry ->
            val handle = entry.savedStateHandle
            val focusTarget by handle.getStateFlow<String?>("draftKeyboardThread", null).collectAsStateWithLifecycle()
            val activeThread by repository.activeThreadId.collectAsStateWithLifecycle()
            val lifecycle by entry.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
            val transfer = focusTarget != null && focusTarget == activeThread && lifecycle == Lifecycle.State.RESUMED
            CompositionLocalProvider(LocalComposerFocusTransfer provides
                if (transfer) ({ handle.set<String?>("draftKeyboardThread", null) }) else null) {
                HomeMainContent(
                    repository = repository,
                    reconnectUiState = reconnectUiState,
                    onReconnectSavedPairing = onReconnectSavedPairing,
                    onWakeSavedComputer = onWakeSavedComputer,
                    onOpenPairingScanner = onOpenPairingScanner,
                    onGitContextChanged = onGitContextChanged,
                    onRecoverDraft = { deviceId, threadId ->
                        val route = NewChatDraftRoute.create(
                            source = NewChatDraftSource.recoveredChat,
                            recoveryThreadId = threadId,
                            recoveryDeviceId = deviceId,
                        )
                        navController.navigate(AppRoutes.newChatDraftRoute(route))
                    },
                )
            }
        }
        composable(
            route = AppRoutes.NewChatDraft,
            arguments =
                listOf(
                    navArgument(AppRoutes.NewChatDraftRouteIdArg) { type = NavType.StringType },
                    navArgument(AppRoutes.NewChatDraftSourceArg) { type = NavType.StringType },
                ) + listOf(
                    AppRoutes.NewChatDraftProjectPathArg,
                    AppRoutes.NewChatDraftRecoveryThreadArg,
                    AppRoutes.NewChatDraftRecoveryDeviceArg,
                ).map { name ->
                    navArgument(name) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }
                },
        ) { entry ->
            val routeId = entry.arguments?.getString(AppRoutes.NewChatDraftRouteIdArg).orEmpty()
            val sourceName = entry.arguments?.getString(AppRoutes.NewChatDraftSourceArg).orEmpty()
            val source =
                NewChatDraftSource.entries.firstOrNull { it.name == sourceName }
                    ?: NewChatDraftSource.generalChat
            val preferredProjectPath = entry.arguments?.getString(AppRoutes.NewChatDraftProjectPathArg)
            NewChatDraftScreen(
                route =
                    NewChatDraftRoute(
                        id = routeId,
                        source = source,
                        preferredProjectPath = preferredProjectPath,
                        recoveryThreadId = entry.arguments?.getString(AppRoutes.NewChatDraftRecoveryThreadArg),
                        recoveryDeviceId = entry.arguments?.getString(AppRoutes.NewChatDraftRecoveryDeviceArg),
                    ),
                repository = repository,
                subscriptionService = AppContainer.subscriptionService,
                onNavigateBack = { navController.popBackStack() },
                onThreadStarted = { threadId, keyboardVisible ->
                    if (keyboardVisible) navController.getBackStackEntry(AppRoutes.Home)
                        .savedStateHandle["draftKeyboardThread"] = threadId
                    navController.popBackStack(AppRoutes.Home, inclusive = false)
                },
                onOpenTerminal = { cdPath ->
                    navController.navigate(AppRoutes.terminalRoute(cdPath))
                },
            )
        }
        composable(AppRoutes.Settings) {
            SettingsScreen(
                authProfiles = settingsProfiles,
                repository = repository,
                onNavigateBack = { navController.popBackStack() },
                onNavigateToAbout = { navController.navigate(AppRoutes.About) },
                onNavigateToWhatsNew = { navController.navigate(AppRoutes.WhatsNew) },
                onNavigateToTesterHq = {
                    if (FeatureFlags.betaEngagementEnabled) {
                        navController.navigate(AppRoutes.TesterHq)
                    }
                },
            )
        }
        composable(AppRoutes.MyDevices) {
            MyDevicesScreen(
                repository = repository,
                onNavigateBack = { navController.popBackStack() },
                onScanQrCode = onOpenPairingScanner,
                onPairWithCode = onOpenPairingCode,
            )
        }
        composable(AppRoutes.Archived) {
            ArchivedChatsScreen(
                repository = repository,
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable(AppRoutes.About) {
            AboutScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(AppRoutes.WhatsNew) {
            WhatsNewScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(AppRoutes.TesterHq) {
            TesterHqScreen(
                repository = AppContainer.betaEngagementRepository,
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable(
            route = "${AppRoutes.Terminal}?${AppRoutes.TerminalCdHintQuery}={${AppRoutes.TerminalCdHintQuery}}",
            arguments =
                listOf(
                    navArgument(AppRoutes.TerminalCdHintQuery) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
        ) { entry ->
            TerminalRoute(
                cdHint = entry.arguments?.getString(AppRoutes.TerminalCdHintQuery),
                onNavigateBack = { navController.popBackStack() },
            )
        }
    }
}
