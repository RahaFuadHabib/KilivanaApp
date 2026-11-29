package com.example.farmapp.supplier

import com.example.farmapp.data.model.canonical.*
import com.example.farmapp.network.canonical.*
import java.math.BigDecimal

data class SupplierProfileDto(val id: Long? = null, val userId: Long? = null, val businessName: String? = null,
    val businessDetails: String? = null, val location: String? = null, val verificationInfo: String? = null,
    val createdAt: String? = null, val updatedAt: String? = null, val images: List<CanonicalProductImageDto>? = null)
data class SupplierProfile(val account: CanonicalAccount, val business: SupplierProfileDto?)
data class SupplyListing(val id: Long, val name: String, val description: String, val unit: String,
    val price: BigDecimal, val available: Int, val reserved: Int, val minimum: Int, val categoryId: Long,
    val status: CanonicalProductStatus, val images: List<CanonicalProductImageDto>, val warehouseId: Long? = null)
data class SupplyDraft(val name: String = "", val description: String = "", val unit: String = "kg",
    val price: String = "", val available: String = "", val minimum: String = "1", val categoryId: Long? = null,
    val warehouseId: Long? = null) {
    override fun toString() = "SupplyDraft(redacted)"
}
data class SupplierMetrics(val total: Int, val active: Int, val pendingApproval: Int, val outOfStock: Int)
fun supplierMetrics(listings: List<SupplyListing>) = SupplierMetrics(listings.size,
    listings.count { it.status == CanonicalProductStatus.ACTIVE },
    listings.count { it.status == CanonicalProductStatus.PENDING_APPROVAL }, listings.count { it.available == 0 })
class SupplierFailure(message: String, val rejected: Boolean = false) : java.io.IOException(message)

fun CanonicalProductDto.toSupply(owner: Long): SupplyListing {
    if (sellerId != owner || sellerType !in setOf("supplier", "SUPPLIER")) throw SupplierFailure("Supply ownership could not be verified.")
    // Reuse the existing pure canonical product validator, not Farmer UI/repository/state.
    val validated = toFarmerProduct()
    return SupplyListing(id!!, validated.name, description.orEmpty(), validated.unit, validated.unitPrice,
        stockQty!! - reservedQty!!, reservedQty, minimumOrderQty!!, categoryId!!, validated.status, images.orEmpty(), warehouseId)
}
enum class SupplyField { NAME, DESCRIPTION, UNIT, PRICE, AVAILABLE, MINIMUM, CATEGORY, WAREHOUSE }

fun SupplyDraft.validationErrors(categories: List<CanonicalCategoryDto>, warehouses: List<SupplierWarehouse>? = null): Map<SupplyField, String> = buildMap {
    if (name.trim().length !in 2..200) put(SupplyField.NAME, "Enter a supply name with 2 to 200 characters.")
    if (description.trim().isEmpty() || description.length > 4000) put(SupplyField.DESCRIPTION, "Enter a description with 1 to 4000 characters.")
    if (unit.trim().isEmpty() || unit.trim().length > 30) put(SupplyField.UNIT, "Enter a unit with 1 to 30 characters.")
    val money = price.toBigDecimalOrNull()
    if (money == null || money < BigDecimal("0.01") || money.scale() > 2 || money.precision() > 16)
        put(SupplyField.PRICE, "Enter a price of at least KES 0.01 with at most 2 decimal places and 16 digits.")
    if (available.toIntOrNull()?.let { it >= 0 } != true) put(SupplyField.AVAILABLE, "Enter available stock as a whole number from 0 to 2147483647.")
    if (minimum.toIntOrNull()?.let { it >= 1 } != true) put(SupplyField.MINIMUM, "Enter a minimum order quantity as a whole number of at least 1.")
    if (categories.none { it.id != null && it.id > 0 && it.id == categoryId && it.active == true && it.type in setOf("supplier", "SUPPLIER") })
        put(SupplyField.CATEGORY, "Select an active Supplier category.")
    if (warehouses != null && warehouses.none { it.id != null && it.id == warehouseId && it.active == true })
        put(SupplyField.WAREHOUSE, "Select an active dispatch warehouse.")
}

fun SupplyDraft.request(categories: List<CanonicalCategoryDto>, reserved: Int = 0,
    warehouses: List<SupplierWarehouse>? = null): CanonicalProductRequest {
    validationErrors(categories, warehouses).values.firstOrNull()?.let { throw SupplierFailure(it, true) }
    val quantity = available.toIntOrNull()
    val min = minimum.toIntOrNull()
    val money = price.toBigDecimalOrNull()
    val category = categories.firstOrNull { it.id == categoryId && it.active == true && it.type in setOf("supplier", "SUPPLIER") }
        ?: throw SupplierFailure("Select an active Supplier category.", true)
    val total = try { Math.addExact(quantity!!, reserved) } catch (_: ArithmeticException) { throw SupplierFailure("Stock quantity is too large.", true) }
    return CanonicalProductRequest(name.trim(), description.trim(), unit.trim(), money!!, total, min!!, category.id!!,
        warehouseId = warehouseId)
}
fun SupplyListing.draft() = SupplyDraft(name, description, unit, price.toPlainString(), available.toString(), minimum.toString(), categoryId, warehouseId)
const val SUPPLIER_ORDERS_BLOCKER = "Supplier orders are read from the authenticated seller-scoped /suppliers/{supplierId}/orders endpoint."
const val SUPPLIER_DELIVERY_BLOCKER = "Supplier delivery summaries are available from /seller/orders/{orderId}/deliveries; detailed driver location remains role-restricted."

data class SupplierPhoto(val bytes: ByteArray, val mime: String = "image/jpeg", val filename: String = "supply.jpg") {
    override fun toString() = "SupplierPhoto(redacted)"
}
fun validateSupplierPhoto(photo: SupplierPhoto) {
    if (photo.mime !in setOf("image/jpeg", "image/png", "image/webp", "image/gif") || photo.bytes.isEmpty() || photo.bytes.size > 5 * 1024 * 1024)
        throw SupplierFailure("Choose a JPEG, PNG, GIF or WebP image no larger than 5 MiB.", true)
    if (!photo.filename.matches(Regex("[a-zA-Z0-9_-]+\\.(jpg|jpeg|png|webp|gif)")))
        throw SupplierFailure("Invalid photo filename.", true)
    val bytes = photo.bytes
    fun starts(vararg signature: Int) = bytes.size >= signature.size && signature.indices.all { (bytes[it].toInt() and 255) == signature[it] }
    val signatureMatches = when (photo.mime) {
        "image/jpeg" -> starts(0xFF, 0xD8, 0xFF)
        "image/png" -> starts(137, 80, 78, 71, 13, 10, 26, 10)
        "image/gif" -> bytes.size >= 6 && String(bytes, 0, 6, Charsets.US_ASCII) in setOf("GIF87a", "GIF89a")
        "image/webp" -> bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        else -> false
    }
    if (!signatureMatches) throw SupplierFailure("The selected file does not match its image format.", true)
}

data class SupplierWarehouseRequest(val name: String, val address: String, val county: String,
    val latitude: Double, val longitude: Double, val contactName: String? = null,
    val contactPhone: String? = null, val operatingHours: String? = null)
data class SupplierWarehouse(val id: Long? = null, val name: String? = null, val address: String? = null,
    val county: String? = null, val latitude: Double? = null, val longitude: Double? = null,
    val contactName: String? = null, val contactPhone: String? = null, val operatingHours: String? = null,
    val active: Boolean? = null, val defaultLocation: Boolean? = null, val createdAt: String? = null, val updatedAt: String? = null)
fun checkedSupplierWarehouse(row: SupplierWarehouse): SupplierWarehouse {
    check(row.id != null && row.id > 0 && !row.name.isNullOrBlank() && !row.address.isNullOrBlank() && !row.county.isNullOrBlank())
    check(row.latitude != null && row.latitude.isFinite() && row.latitude in -90.0..90.0)
    check(row.longitude != null && row.longitude.isFinite() && row.longitude in -180.0..180.0)
    check(row.active != null && row.defaultLocation != null)
    return row
}
