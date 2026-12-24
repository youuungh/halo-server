package com.ninezero.features.commerce.data

import com.ninezero.core.database.entities.commerce.CartDao
import com.ninezero.core.database.entities.commerce.ProductDao
import com.ninezero.core.database.entities.user.UserDao

data class CartRow(
    val cart: CartDao,
    val product: ProductDao,
    val creator: UserDao
)

interface CartRepository {

    // 장바구니 생성
    suspend fun createCartItem(userId: Int, productId: Int, quantity: Int): CartDao

    // 장바구니 조회
    suspend fun findCartById(cartId: Int): CartDao?
    suspend fun findUserCart(userId: Int): List<CartDao>
    suspend fun findUserCartWithProducts(userId: Int): List<CartRow>
    suspend fun findCartItem(userId: Int, productId: Int): CartDao?

    // 카운트
    suspend fun countCartItems(userId: Int): Int

    // 장바구니 수정
    suspend fun updateCartItemQuantity(cartId: Int, quantity: Int): CartDao?

    // 장바구니 삭제
    suspend fun deleteCartItem(cartId: Int): Boolean
    suspend fun deleteCartItems(cartIds: Collection<Int>): Boolean
    suspend fun clearUserCart(userId: Int): Boolean
}
