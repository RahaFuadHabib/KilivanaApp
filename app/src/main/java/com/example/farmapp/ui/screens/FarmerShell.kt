package com.example.farmapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.farmapp.data.model.AuthResponse
import com.example.farmapp.data.remote.ApiClient
import com.example.farmapp.farmerpurchases.FarmerSellerOrdersApi
import com.example.farmapp.farmerpurchases.FarmerSellerOrdersRepository
import com.example.farmapp.network.TokenManager
import com.example.farmapp.ui.navigation.FarmerDestination
import com.example.farmapp.finance.*
import com.example.farmapp.ui.theme.ForestGreen
import com.example.farmapp.ui.theme.HarvestAmber

/** Farmer UI only. Identity and logout remain owned by the existing auth ViewModel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FarmerShell(
    auth: AuthResponse,
    isLoading: Boolean,
    errorMessage: String?,
    onLogout: () -> Unit,
    isDarkTheme: Boolean,
    onToggleTheme: () -> Unit,
    modifier: Modifier = Modifier
) {
    var destination by rememberSaveable { mutableStateOf(FarmerDestination.HOME) }
    var walletOpen by rememberSaveable { mutableStateOf(false) }
    var homeWalletAction by rememberSaveable { mutableStateOf<FarmerWalletAction?>(null) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var trackingFrom by rememberSaveable { mutableStateOf<FarmerDestination?>(null) }
    if (searchOpen) AlertDialog(onDismissRequest = { searchOpen = false },
        title = { Text("Search your farm") },
        text = { OutlinedTextField(value = searchQuery, onValueChange = { searchQuery = it },
            label = { Text("Crops, orders, supplies") }, singleLine = true) },
        confirmButton = { TextButton(onClick = { searchOpen = false }) { Text("Search") } },
        dismissButton = { TextButton(onClick = { searchQuery = ""; searchOpen = false }) { Text("Clear") } })
    val savedTabs = rememberSaveableStateHolder()
    val cropPhotos = rememberCropPhotoController(auth.userId)
    val scope = rememberCoroutineScope()
    val repository = remember { com.example.farmapp.repository.ProductRepository(com.example.farmapp.data.remote.ApiClient.farmApiService) }
    val farmsApi = remember(auth.userId) { ApiClient.authenticatedService(com.example.farmapp.repository.FarmerFarmsApi::class.java) }
    val farmsRepository = remember(auth.userId) { com.example.farmapp.repository.FarmerFarmsRepository(farmsApi, TokenManager, TokenManager.session.value) }
    var farms by remember(auth.userId) { mutableStateOf<List<com.example.farmapp.repository.FarmerFarm>>(emptyList()) }
    var farmsLoading by remember(auth.userId) { mutableStateOf(false) }
    var farmsBusy by remember(auth.userId) { mutableStateOf(false) }
    var farmsError by remember(auth.userId) { mutableStateOf<String?>(null) }
    var farmsMessage by remember(auth.userId) { mutableStateOf<String?>(null) }
    var products by remember { mutableStateOf<List<com.example.farmapp.data.model.FarmerProductResponse>>(emptyList()) }
    var productsLoaded by remember { mutableStateOf(false) }
    var productsError by remember { mutableStateOf<String?>(null) }
    fun acceptProducts(rows: List<com.example.farmapp.data.model.FarmerProductResponse>) {
        products = rows
        productsLoaded = true
        productsError = null
    }
    val productRefresh = remember { CropRefreshController() }
    val detailRefresh = remember { CropDetailRefreshController() }
    val loadingProducts = productRefresh.refreshing
    var confirmNewAttempt by remember { mutableStateOf(false) }
    var recoveryProduct by remember { mutableStateOf<com.example.farmapp.data.model.FarmerProductResponse?>(null) }
    var publishing by remember { mutableStateOf(false) }
    var publishMessage by remember { mutableStateOf<String?>(null) }
    var categories by remember { mutableStateOf(CategoryCatalog(loading = true)) }
    suspend fun refreshCategories() {
        categories = categories.copy(loading = true, error = null)
        try { categories = CategoryCatalog(items = repository.categories(), loaded = true) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { categories = categories.copy(loading = false,
            error = "Unable to load categories. Check your connection and retry.") }
    }
    LaunchedEffect(auth.userId) { refreshCategories() }
    suspend fun refreshFarms() {
        if (!repository.canonical || farmsLoading) return
        farmsLoading = true
        farmsError = null
        try { farms = farmsRepository.mine() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { farmsError = e.message ?: "My Farms could not be loaded. Retry." }
        finally { farmsLoading = false }
    }
    LaunchedEffect(auth.userId, repository.canonical) { refreshFarms() }
    val createFarm: (com.example.farmapp.network.canonical.CanonicalFarmRequest) -> Unit = { request ->
        if (!farmsBusy) {
            farmsBusy = true
            farmsError = null
            farmsMessage = null
            scope.launch {
                try {
                    val created = farmsRepository.create(request)
                    farms = (farms.filterNot { it.id == created.id } + created).sortedByDescending { it.id }
                    farmsMessage = when (created.status) {
                        "ACTIVE" -> "Farm created as Active. Admin can assign an inspector to review it."
                        else -> "Farm submitted as Pending for Admin review and inspection assignment."
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    // A timed-out POST may already have created the farm. Reconcile by exact
                    // owner-entered fields before showing any option to submit again.
                    val rows = runCatching { farmsRepository.mine() }.getOrNull()
                    if (rows != null) farms = rows
                    val matches = rows.orEmpty().filter { it.name == request.name && it.county == request.county &&
                        it.address == request.address && it.sizeAcres == request.sizeAcres && it.ownershipType == request.ownershipType }
                    if (matches.size == 1) farmsMessage = when (matches.single().status) {
                        "ACTIVE" -> "Farm registration confirmed as Active. Admin can assign an inspector to review it."
                        else -> "Farm registration confirmed as Pending for Admin review and inspection assignment."
                    }
                    else farmsError = "Farm registration was not confirmed. Refresh My Farms before submitting again to avoid duplicates."
                } finally { farmsBusy = false }
            }
        }
    }
    var selectedCropId by rememberSaveable { mutableStateOf<String?>(null) }
    var showingCropOrders by rememberSaveable { mutableStateOf(false) }
    var managementBusy by remember { mutableStateOf(false) }
    var managementMessage by remember { mutableStateOf<String?>(null) }
    var removalId by remember { mutableStateOf<String?>(null) }
    val orderRefresh = remember { FarmerOrdersRefreshController() }
    val orders = orderRefresh.orders
    val ordersError = orderRefresh.error
    val loadingOrders = orderRefresh.refreshing
    val overviewSession = remember(auth.userId) { TokenManager.session.value }
    val walletContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val homeWallet = remember(overviewSession.generation) {
        val source=SellerWalletRepository(ApiClient.sellerWalletApi,TokenManager,overviewSession,WalletSellerRole.FARMER)
        WalletCardController(source::load,
            WalletVisibilityPreferences(walletContext,com.example.farmapp.BuildConfig.API_BASE_URL,auth.userId)) {
            farmerOverviewSessionMatches(overviewSession,TokenManager.session.value)
        }
    }
    val homeWalletState by homeWallet.state.collectAsState()
    LaunchedEffect(homeWalletAction,walletOpen) {
        if (homeWalletAction == FarmerWalletAction.HISTORY || walletOpen) homeWallet.refresh()
    }
    val supplyOverview = remember(auth.userId) { FarmerOverviewCountController {
        farmerOverviewSessionMatches(overviewSession, TokenManager.session.value)
    } }
    val supplyHistory = remember(auth.userId) { com.example.farmapp.farmerpurchases.FarmerCheckoutRepository(
        ApiClient.buyerOrdersApi, TokenManager, overviewSession) }
    val sellerOrderRefresh = remember(auth.userId) { FarmerSellerOrdersRefreshController() }
    val sellerOrdersApi = remember { ApiClient.authenticatedService(FarmerSellerOrdersApi::class.java) }
    val manager = remember(repository) { CropManagement(
        update = { id, request -> repository.update(id, request); Unit },
        unlist = { repository.unlist(it) }, mine = { repository.mine() }) }
    val cropSave = remember(manager) { CropSaveController(manager) }
    val lifecycle = remember(repository) { CropLifecycleController(
        mutate = { id, action -> repository.lifecycle(id, action); Unit },
        mine = { repository.mine() }, detail = { repository.detail(it) }) }
    suspend fun refreshOrders() { orderRefresh.refresh { repository.orders() } }
    suspend fun refreshSellerOrders() {
        sellerOrderRefresh.refresh {
            FarmerSellerOrdersRepository(sellerOrdersApi, TokenManager, overviewSession).list()
        }
    }
    LaunchedEffect(destination, auth.userId, repository.canonical) {
        if (repository.canonical && destination == FarmerDestination.ORDERS) refreshSellerOrders()
    }
    val selectedCrop = products.firstOrNull { it.productId == selectedCropId }
    val sellerOrders = orders?.let { cropOrders(it, auth.userId) }
    val selectedOrders = orders?.let { cropOrders(it, auth.userId, selectedCropId) }
    if (removalId != null) {
        val removalProduct = products.firstOrNull { it.productId == removalId }
        AlertDialog(onDismissRequest = { removalId = null; manager.cancelRemoval() },
            title = { Text("Remove ${removalProduct?.name.orEmpty()} from your listings?") },
            text = { Text("This unlists the crop from the marketplace. Existing orders are kept.") },
            confirmButton = { TextButton(onClick = {
                val id = removalId!!
                removalId = null
                managementBusy = true
                scope.launch {
                    try {
                        acceptProducts(manager.confirmRemoval(id))
                        productsError = null
                        selectedCropId = null
                        showingCropOrders = false
                        destination = FarmerDestination.HOME
                        publishMessage = "Crop removed from marketplace listings."
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { managementMessage = "Removal was not confirmed. Refresh My Crops before retrying. " + productError(e) }
                    finally { managementBusy = false }
                }
            }) { Text("Unlist crop") } },
            dismissButton = { TextButton(onClick = { removalId = null; manager.cancelRemoval() }) { Text("Cancel") } })
    }
    suspend fun refreshProducts() {
        productRefresh.refresh(
            load = {
                val loaded = repository.mine()
                val id = selectedCropId
                if (repository.canonical && id != null && loaded.any { it.productId == id }) {
                    val detail = repository.detail(id)
                    loaded.map { if (it.productId == id) detail else it }
                } else loaded
            },
            onSuccess = { acceptProducts(it); lifecycle.refreshed() },
            onFailure = { productsError = productError(it) }
        )
    }
    suspend fun refreshOverview() = coroutineScope {
        launch { refreshProducts() }
        launch { homeWallet.refresh() }
        if (repository.canonical) {
            launch { refreshSellerOrders() }
            launch { supplyOverview.refresh {
                supplyHistory.listOrders(overviewSession.auth!!.userId.toLong()).let { response ->
                    if (!response.isSuccessful) {
                        response.errorBody()?.close()
                        throw FarmerOverviewReadFailure(response.code())
                    }
                    checkNotNull(response.body()).requireData().size
                }
            } }
        } else launch { refreshOrders() }
    }
    val overviewLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(destination,overviewLifecycle) {
        if (destination == FarmerDestination.PROFILE) overviewLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) { scope.launch { homeWallet.refresh() }.join(); delay(30_000) }
        }
    }
    LaunchedEffect(destination, selectedCropId, trackingFrom, homeWalletAction, walletOpen, overviewLifecycle, auth.userId) {
        if (destination == FarmerDestination.HOME && selectedCropId == null && trackingFrom == null && homeWalletAction == null && !walletOpen) overviewLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Only the visible, foreground dashboard polls; navigation and foreground re-entry refresh immediately.
            while (isActive) {
                // An in-flight shared read may finish after navigation; the next screen reuses it.
                scope.launch { refreshOverview() }.join()
                delay(30_000)
            }
        }
    }
    LaunchedEffect(auth.userId) {
        refreshProducts()
        if (!repository.canonical) refreshOrders()
    }
    val publish: () -> Unit = {
        if (!publishing && !cropPhotos.busy) {
            publishing = true
            scope.launch {
                val original = cropPhotos.draft
                try {
                    original.validationError()?.let { throw com.example.farmapp.repository.ProductFailure(it) }
                    if (original.productId == null && farms.none { it.id == original.farmId && it.canDispatchFrom })
                        throw com.example.farmapp.repository.ProductFailure("Select one of your Admin-approved active farms before uploading produce.")
                    if (original.productId == null && !categories.contains(original.categoryId))
                        throw com.example.farmapp.repository.ProductFailure("Load categories and select an available category before publishing.")
                    // Validate every original before creating a listing; streaming bodies are small handles.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { original.photos.forEach { cropPhotos.storage.multipart(it) } }
                    val publisher = CropPublisher(
                        create = { repository.create(it).productId },
                        upload = { id, name -> repository.upload(id, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { cropPhotos.storage.multipart(name) }); Unit },
                        mine = { repository.mine() })
                    acceptProducts(publisher.publish(original, cropPhotos.update) { publishMessage = it })
                    productsError = null
                    original.photos.forEach { cropPhotos.storage.delete(it) }
                    publishMessage = "Produce submitted to Admin for approval. It will appear in the marketplace after approval."
                    destination = FarmerDestination.HOME
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { publishMessage = "Publishing stopped. Your draft and recorded progress are kept. " + productError(e) }
                finally { publishing = false }
            }
        }
    }
    BackHandler(enabled = homeWalletAction != null || walletOpen || trackingFrom != null || selectedCropId != null || destination.backDestination() != null) {
        if (!managementBusy) {
            if (homeWalletAction != null) homeWalletAction = null
            else if (walletOpen) walletOpen = false
            else if (trackingFrom != null) trackingFrom = null
            else if (showingCropOrders) showingCropOrders = false
            else if (selectedCropId != null) selectedCropId = null
            else destination = destination.backDestination() ?: FarmerDestination.HOME
        }
    }
    val checkCreation: () -> Unit = {
        if (!publishing) {
            publishing = true
            scope.launch {
                try {
                    acceptProducts(repository.mine())
                    productsError = null
                    val draft = cropPhotos.draft
                    val matches = products.filter { (draft.categoryId == null || it.categoryId == draft.categoryId) && it.name == draft.name.trim() && it.unit == draft.unit.label &&
                        it.availableQuantity.compareTo(draft.quantity.toBigDecimal()) == 0 &&
                        it.unitPrice.compareTo(draft.pricePerUnit.toBigDecimal()) == 0 && it.description == draft.description.trim() }
                    if (matches.size == 1) recoveryProduct = matches.first()
                    else if (matches.isEmpty()) confirmNewAttempt = true
                    else { destination = FarmerDestination.HOME; publishMessage = "Several matching listings exist. Select the correct listing to resume." }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { publishMessage = productError(e) }
                finally { publishing = false }
            }
        }
    }
    if (confirmNewAttempt) AlertDialog(onDismissRequest = { confirmNewAttempt = false },
        title = { Text("Try creating again?") },
        text = { Text("My Crops returned no listing matching this draft. If the earlier server request is still finishing, another attempt could create a duplicate. Check the backend before retrying if unsure.") },
        confirmButton = { TextButton(onClick = {
            cropPhotos.update(cropPhotos.draft.copy(creationUncertain = false))
            confirmNewAttempt = false
            publishMessage = "Draft ready. Review and publish when you are ready."
        }) { Text("Allow new attempt") } },
        dismissButton = { TextButton(onClick = { confirmNewAttempt = false }) { Text("Keep draft") } })
    recoveryProduct?.let { product ->
        AlertDialog(onDismissRequest = { recoveryProduct = null }, title = { Text("Resume this listing?") },
            text = { Text("Use ${product.name} for the pending draft's photos? This will not create another product. Verify its quantity and price first.") },
            confirmButton = { TextButton(onClick = {
                val current = cropPhotos.draft
                if ((current.categoryId == null || product.categoryId == current.categoryId) && product.name == current.name.trim() && product.unit == current.unit.label &&
                    product.availableQuantity.compareTo(current.quantity.toBigDecimal()) == 0 &&
                    product.unitPrice.compareTo(current.pricePerUnit.toBigDecimal()) == 0 && product.description == current.description.trim()) {
                    val uploaded = product.images.mapNotNull { it.fileName }.toSet()
                    val completed = current.photos.takeWhile { photo -> uploaded.any { it.substringBeforeLast('.') == photo.substringBeforeLast('.') } }.size
                    cropPhotos.update(current.copy(productId = product.productId, creationUncertain = false, uploadedPhotos = completed,
                        categoryId = product.categoryId, categoryName = product.categoryName))
                    destination = FarmerDestination.ADD
                    publishMessage = "Existing listing selected. Resume publishing to upload pending photos."
                } else { publishMessage = "This listing does not match the pending draft. Choose the matching listing." }
                recoveryProduct = null
            }) { Text("Use listing") } }, dismissButton = { TextButton(onClick = { recoveryProduct = null }) { Text("Cancel") } })
    }
    // Farmer-scoped surfaces keep other roles' existing themes unchanged.
    val colors = MaterialTheme.colorScheme.copy(
        background = if (isDarkTheme) Color(0xFF101C16) else Color(0xFFFEFDFC),
        surface = if (isDarkTheme) Color(0xFF101C16) else Color(0xFFFEFDFC)
    )
    MaterialTheme(colorScheme = colors) {
        Scaffold(
            modifier = modifier.fillMaxSize(),
            topBar = {
                Box(Modifier.fillMaxWidth().background(ForestGreen)) {
                    Row(
                        Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 56.dp).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text("Kilivana", style = MaterialTheme.typography.titleLarge, color = Color.White)
                            if (destination == FarmerDestination.HOME)
                                Text("Farmer Portal", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.8f))
                        }
                        if (destination == FarmerDestination.HOME) {
                            IconButton(onClick = { searchOpen = true }) {
                                Icon(Icons.Default.Search, contentDescription = "Search your farm", tint = Color.White)
                            }
                            com.example.farmapp.ui.components.FarmerThemeToggle(isDarkTheme, onToggleTheme, iconOnly = true)
                            IconButton(onClick = onLogout, enabled = !isLoading) {
                                Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = "Log Out", tint = Color.White)
                            }
                        }
                    }
                }
            },
            bottomBar = {
                FarmerBottomBar(destination) { tab ->
                    if (!managementBusy) { walletOpen = false; homeWalletAction = null; trackingFrom = null; selectedCropId = null; showingCropOrders = false; destination = tab }
                }
            }
        ) { padding ->
            savedTabs.SaveableStateProvider(destination.name) {
                val contentModifier = Modifier.fillMaxSize().padding(padding)
                if (homeWalletAction != null) FarmerWalletDestination(checkNotNull(homeWalletAction),homeWalletState,contentModifier,
                    onBack={homeWalletAction=null},onRetry={scope.launch { homeWallet.refresh() }})
                else if (walletOpen) Box(contentModifier.verticalScroll(rememberScrollState())) {
                    SellerWalletContent(WalletSellerRole.FARMER,sharedState=homeWalletState,
                        onRefreshWallet={scope.launch { homeWallet.refresh() }},onToggleBalance=homeWallet::toggleVisibility,
                        onWalletAction={homeWalletAction=it},backLabel=if(destination==FarmerDestination.HOME) "Back to home" else "Back to profile",onBack={walletOpen=false})
                }
                else if (trackingFrom != null) FarmerTrackingScreen(contentModifier) { trackingFrom = null }
                else when (destination) {
                    FarmerDestination.HOME -> if (selectedCrop != null) {
                        if (showingCropOrders) FarmerOrdersScreen(selectedOrders, ordersError, loadingOrders,
                            selectedCrop.name, contentModifier, { showingCropOrders = false }, { scope.launch { refreshOrders() } },
                            onTracking = { trackingFrom = FarmerDestination.ORDERS })
                        else CropDetailScreen(selectedCrop, contentModifier, managementBusy, managementMessage ?: if (loadingOrders && orders == null) "Loading order count..." else ordersError,
                            selectedOrders?.size, { selectedCropId = null },
                            { showingCropOrders = true; scope.launch { refreshOrders() } },
                            onSave = { draft ->
                                if (!managementBusy && cropSave.begin()) {
                                    managementBusy = true
                                    managementMessage = null
                                    scope.launch {
                                        try {
                                            cropSave.save(selectedCrop, draft, onProducts = {
                                                acceptProducts(it)
                                            }, validate = {
                                                if (!categories.contains(draft.categoryId)) throw com.example.farmapp.repository.ProductFailure("Select an available backend category.")
                                            })
                                        } finally { managementBusy = false }
                                    }
                                }
                            }, onRemove = { manager.requestRemoval(selectedCrop.productId); removalId = selectedCrop.productId },
                            categories = categories, onRetryCategories = { scope.launch { refreshCategories() } }, saveState = cropSave.state,
                            refreshing = detailRefresh.refreshing || loadingProducts || loadingOrders,
                            refreshError = productsError,
                            canonicalLifecycle = repository.canonical, authenticatedUserId = auth.userId, authenticatedRole = auth.role,
                            lifecycleBlocked = lifecycle.refreshRequired,
                            onLifecycle = { action ->
                                if (!managementBusy && !loadingProducts && lifecycle.begin()) {
                                    managementBusy = true
                                    managementMessage = null
                                    cropSave.reset()
                                    scope.launch {
                                        try {
                                            lifecycle.execute(selectedCrop.productId, action,
                                                onProducts = { acceptProducts(it) },
                                                onDeleted = { selectedCropId = null; showingCropOrders = false })
                                            managementMessage = lifecycle.message
                                            publishMessage = lifecycle.message
                                        } finally { managementBusy = false }
                                    }
                                }
                            },
                            onRefresh = { if (!managementBusy && !loadingProducts && !loadingOrders) scope.launch { detailRefresh.refresh(::refreshProducts, ::refreshOrders) } })
                    } else FarmerScreen(contentModifier,
                        farmerName = auth.fullName, showCreateAction = false, searchQuery = searchQuery,
                        realProducts = products.filter { it.status !in setOf("HIDDEN", "DELETED") }, productsError = productsError, productsLoading = loadingProducts,
                        onRefreshProducts = { scope.launch { refreshProducts() } }, publishMessage = publishMessage,
                        onResumeExisting = if (cropPhotos.draft.creationUncertain && !publishing) ({ recoveryProduct = it }) else null,
                        onOpenCrop = { cropSave.reset(); selectedCropId = it.productId; showingCropOrders = false; managementMessage = null; scope.launch { refreshOrders() } },
                        onOpenSupplies = { destination = FarmerDestination.SUPPLIES }, onOpenOrders = { destination = FarmerDestination.ORDERS },
                        onOpenFarms = { destination = FarmerDestination.FARMS },
                        realSellerOrders = if (repository.canonical) sellerOrderRefresh.orders else null,
                        sellerOrdersLoading = sellerOrderRefresh.refreshing,
                        sellerOrdersError = sellerOrderRefresh.error,
                        onRefreshSellerOrders = { scope.launch { refreshSellerOrders() } },
                        realSupplyCount = supplyOverview.count, suppliesLoading = supplyOverview.loading,
                        suppliesError = supplyOverview.error, productsLoaded = productsLoaded,
                        onRefreshOverview = { scope.launch { refreshOverview() } },
                        walletState = homeWalletState, onWalletOpen = { walletOpen=true },
                        onWalletRetry = { scope.launch { homeWallet.refresh() } })
                    FarmerDestination.ORDERS -> if (repository.canonical) {
                        FarmerSellerOrdersScreen(sellerOrderRefresh.orders, sellerOrderRefresh.error,
                            sellerOrderRefresh.refreshing, contentModifier) { scope.launch { refreshSellerOrders() } }
                    } else FarmerOrdersScreen(sellerOrders, ordersError, loadingOrders,
                        null, contentModifier, null, { scope.launch { refreshOrders() } },
                        onTracking = { trackingFrom = FarmerDestination.ORDERS })
                    FarmerDestination.ADD -> AddCropScreen(cropPhotos, contentModifier, publishing, publishMessage, publish, checkCreation,
                        categories, { scope.launch { refreshCategories() } }, farms, farmsLoading, farmsError,
                        { scope.launch { refreshFarms() } }, { destination = FarmerDestination.FARMS })
                    FarmerDestination.FARMS -> FarmerFarmsScreen(farms, farmsLoading, farmsBusy, farmsError, farmsMessage,
                        { scope.launch { refreshFarms() } }, createFarm, contentModifier)
                    FarmerDestination.MAP -> FarmerMapScreen(contentModifier)
                    FarmerDestination.SUPPLIES -> FarmerSuppliesScreen(contentModifier) { trackingFrom = FarmerDestination.SUPPLIES }
                    FarmerDestination.PROFILE -> FarmerProfileScreen(auth, errorMessage, contentModifier, isDarkTheme, onToggleTheme, onLogout, isLoading,
                        onOpenWallet = { walletOpen = true },walletState=homeWalletState)
                }
            }
        }
    }
}

@Composable
internal fun FarmerBottomBar(destination: FarmerDestination, onSelect: (FarmerDestination) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shadowElevation = 6.dp, color = colors.surface) {
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding()) {
            // Five equal columns put Add in the center; large text remains scrollable.
            val itemWidth = maxOf(52.dp, maxWidth / 5, 52.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                FarmerDestination.bottomTabs.forEach { tab ->
                    val active = destination == tab
                    if (tab == FarmerDestination.ADD) {
                        Column(Modifier.width(itemWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                            FilledIconButton(onClick = { onSelect(tab) },
                                modifier = Modifier.size(52.dp).border(if (active) 3.dp else 0.dp,
                                    if (active) colors.primary else Color.Transparent, CircleShape)
                                    .semantics { selected = active },
                                shape = CircleShape,
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = HarvestAmber, contentColor = ForestGreen)) {
                                Icon(Icons.Default.Add, contentDescription = "Add crop", modifier = Modifier.size(32.dp))
                            }
                            Text("Add", style = MaterialTheme.typography.labelMedium,
                                color = if (active) colors.primary else colors.onSurfaceVariant)
                        }
                    } else {
                        Surface(onClick = { onSelect(tab) },
                            modifier = Modifier.width(itemWidth).heightIn(min = 72.dp).semantics { selected = active },
                            color = Color.Transparent) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                Surface(shape = CircleShape, color = if (active) colors.primaryContainer else Color.Transparent) {
                                    Icon(tab.icon(), contentDescription = tab.label, modifier = Modifier.padding(10.dp).size(24.dp),
                                        tint = if (active) colors.primary else colors.onSurfaceVariant)
                                }
                                Text(tab.label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                    color = if (active) colors.primary else colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun FarmerDestination.icon(): ImageVector = when (this) {
    FarmerDestination.HOME -> Icons.Default.Home
    FarmerDestination.ORDERS -> Icons.Default.ShoppingBag
    FarmerDestination.ADD -> Icons.Default.Add
    FarmerDestination.MAP -> Icons.Default.LocationOn
    FarmerDestination.SUPPLIES -> Icons.Default.Agriculture
    FarmerDestination.PROFILE -> Icons.Default.Person
    FarmerDestination.FARMS -> Icons.Default.Agriculture
}

@Composable
internal fun FarmerFeatureShell(title: String, icon: ImageVector, description: String, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(32.dp))
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(icon, null, Modifier.padding(24.dp).size(48.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FarmerAccount(auth: AuthResponse, errorMessage: String?, modifier: Modifier,
    isDarkTheme: Boolean, onToggleTheme: () -> Unit, onLogout: () -> Unit, isLoading: Boolean) {
    FarmerAccount(FarmerAccountDetails(auth.fullName, auth.email, auth.username, auth.phoneNumber, auth.region, auth.verificationStatus),
        errorMessage, modifier, isDarkTheme, onToggleTheme, onLogout, isLoading)
}

/** Display fields only; demo profiles are never AuthResponse/session objects. */
internal data class FarmerAccountDetails(val fullName: String, val email: String, val username: String? = null,
    val phoneNumber: String? = null, val region: String? = null, val verificationStatus: String? = null)

@Composable
internal fun FarmerAccount(auth: FarmerAccountDetails, errorMessage: String?, modifier: Modifier,
    isDarkTheme: Boolean, onToggleTheme: () -> Unit, onLogout: () -> Unit, isLoading: Boolean, demoMode: Boolean = false) {
    var showAbout by rememberSaveable { mutableStateOf(false) }
    if (showAbout) AlertDialog(onDismissRequest = { showAbout = false },
        title = { Text("About Kilivana") },
        text = { Text("Kilivana connects farmers, buyers, suppliers and inspectors. Manage your crop listings, incoming orders and farm map from your farmer account.") },
        confirmButton = { TextButton(onClick = { showAbout = false }) { Text("Close") } })
    Column(modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Profile", style = MaterialTheme.typography.headlineSmall)
        Text(auth.fullName, style = MaterialTheme.typography.titleLarge)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (demoMode) "Demonstration farmer · Sample details" else "Farmer account", style = MaterialTheme.typography.titleMedium)
                Text("Email: ${auth.email}")
                auth.username?.let { Text("Username: $it") }
                auth.phoneNumber?.let { Text("Phone: $it") }
                auth.region?.let { Text("Region: $it") }
                auth.verificationStatus?.let { Text("Verification: $it") }
            }
        }
        if (demoMode) Text("Demo changes are local to this session and are never sent to a server.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = { showAbout = true }, modifier = Modifier.fillMaxWidth()) { Text("About") }
        OutlinedButton(onClick = onToggleTheme, modifier = Modifier.fillMaxWidth()) {
            Text(if (isDarkTheme) "Theme: Dark · Switch to light" else "Theme: Light · Switch to dark")
        }
        OutlinedButton(onClick = onLogout, enabled = !isLoading, modifier = Modifier.fillMaxWidth()) { Text(if (demoMode) "Exit Demo Mode / Logout" else "Logout") }
        if (errorMessage != null) Text(errorMessage, color = MaterialTheme.colorScheme.error)
    }
}

internal fun productError(error: Exception): String = when (error) {
    is com.example.farmapp.repository.ProductFailure -> error.message ?: "Unable to publish crop."
    is com.example.farmapp.network.canonical.CanonicalResponseFailure ->
        "The backend rejected the request${error.errorCode?.let { " ($it)" }.orEmpty()}. Check crop details and retry."
    is com.example.farmapp.network.canonical.CanonicalContractException ->
        "The backend returned invalid data: ${error.message ?: "the response could not be read"}."
    is java.io.IOException ->
        "Unable to connect to Kilivana. Check your internet connection and app backend configuration, then retry."
    is IllegalStateException -> if (error.message?.startsWith("The previous creation result is unknown") == true)
        "The previous creation result is unknown. Refresh My Crops to check your listing."
    else "The backend returned an unexpected response. Refresh My Crops before retrying."
    is IllegalArgumentException -> error.message ?: "Check the crop details and retry."
    else -> "Publishing could not be completed. Refresh My Crops before retrying."
}
