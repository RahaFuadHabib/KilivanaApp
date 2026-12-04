package com.example.farmapp.ui.screens

import com.example.farmapp.network.canonical.CanonicalContractException
import com.example.farmapp.network.canonical.CanonicalResponseFailure
import com.example.farmapp.repository.ProductFailure
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FarmerProductErrorTest {
    @Test fun connectionErrorsAreNotUsedForBackendContractFailures() {
        val connection = productError(IOException("offline"))
        val contract = productError(CanonicalContractException("Missing product images"))
        val rejection = productError(CanonicalResponseFailure("VALIDATION_ERROR"))

        assertTrue(connection.contains("connect"))
        assertFalse(contract.contains("connect"))
        assertTrue(contract.contains("Missing product images"))
        assertFalse(rejection.contains("connect"))
        assertTrue(rejection.contains("VALIDATION_ERROR"))
    }

    @Test fun productFailuresKeepTheirBackendMessage() {
        assertTrue(productError(ProductFailure("Stock must be a whole number")).contains("Stock must be a whole number"))
    }
}
