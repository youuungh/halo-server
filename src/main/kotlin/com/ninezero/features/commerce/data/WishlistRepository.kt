package com.ninezero.features.commerce.data

import com.ninezero.core.common.util.PageCursor
import com.ninezero.core.database.entities.commerce.ProductDao
import com.ninezero.core.database.entities.commerce.WishlistDao
import com.ninezero.core.database.entities.user.UserDao

data class WishlistRow(
    val wishlist: WishlistDao,
    val product: ProductDao,
    val creator: UserDao
)

data class WishlistToggleResult(
    val isWishlisted: Boolean,
    val wishlistCount: Int
)

interface WishlistRepository {

    // 위시리스트 추가·해제
    suspend fun toggleWishlist(
        userId: Int,
        productId: Int
    ): WishlistToggleResult

    // 위시리스트 조회
    suspend fun isInWishlist(userId: Int, productId: Int): Boolean

    suspend fun findWishlistWithProducts(
        userId: Int,
        cursor: PageCursor?,
        limit: Int
    ): List<WishlistRow>

    // 위시리스트 삭제
    suspend fun deleteWishlist(userId: Int, productId: Int): Boolean

    // 탈퇴 정리
    suspend fun deactivateAllByUser(userId: Int): Int
}
