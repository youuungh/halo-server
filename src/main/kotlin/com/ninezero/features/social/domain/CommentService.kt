package com.ninezero.features.social.domain

import com.ninezero.core.cache.CacheKeys
import com.ninezero.core.cache.CacheService
import com.ninezero.core.common.config.BookmarkTargetType
import com.ninezero.core.common.config.CommentSortType
import com.ninezero.core.common.config.Constants
import com.ninezero.core.common.config.LikeType
import com.ninezero.core.common.config.MediaDraftTargetType
import com.ninezero.core.common.config.MediaType
import com.ninezero.core.common.config.PostContextType
import com.ninezero.core.common.config.PostStatus
import com.ninezero.core.common.config.UserCommentSortType
import com.ninezero.core.common.exception.*
import com.ninezero.core.common.util.*
import com.ninezero.core.database.entities.social.CommentDao
import com.ninezero.core.database.entities.social.CommentMediaDao
import com.ninezero.core.database.entities.social.CommentMediaTable
import com.ninezero.core.database.entities.social.PostDao
import com.ninezero.core.database.entities.user.UserDao
import com.ninezero.core.storage.FileUploadService
import com.ninezero.core.storage.ImageProcessingService
import com.ninezero.core.storage.StorageConfig
import com.ninezero.core.storage.VideoProcessingService
import com.ninezero.features.notification.domain.NotificationSender
import com.ninezero.features.social.batchLoadCommentMediaItems
import com.ninezero.features.social.batchLoadPostMediaItems
import com.ninezero.features.social.data.BookmarkRepository
import com.ninezero.features.social.data.CommentRepository
import com.ninezero.features.social.data.FollowRepository
import com.ninezero.features.social.data.LikeRepository
import com.ninezero.features.social.data.PostRepository
import com.ninezero.features.social.extractMentions
import com.ninezero.features.social.findMentionIds
import com.ninezero.features.social.mentionsIn
import com.ninezero.features.social.presentation.models.response.*
import com.ninezero.features.social.resolveMediaEditPlan
import com.ninezero.features.social.toCommentResponse
import com.ninezero.features.social.toMediaItemResponse
import com.ninezero.features.upload.domain.MediaDraftService
import com.ninezero.features.upload.domain.validateImageParts
import com.ninezero.features.user.data.BlockedUserRepository
import com.ninezero.features.user.data.UserRepository
import com.ninezero.features.user.presentation.models.response.UserPreviewResponse
import com.ninezero.features.user.presentation.models.response.UserSummaryResponse
import com.ninezero.features.user.toUserPreviewResponse
import com.ninezero.features.user.toUserSummaryResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq

class CommentService(
    private val commentRepository: CommentRepository,
    private val postRepository: PostRepository,
    private val likeRepository: LikeRepository,
    private val bookmarkRepository: BookmarkRepository,
    private val userRepository: UserRepository,
    private val blockedUserRepository: BlockedUserRepository,
    private val followRepository: FollowRepository,
    private val notificationSender: NotificationSender,
    private val postService: PostService,
    private val mediaDraftService: MediaDraftService,
    private val fileUploadService: FileUploadService,
    private val imageProcessingService: ImageProcessingService,
    private val videoProcessingService: VideoProcessingService,
    private val coroutineScope: CoroutineScope,
    private val cacheService: CacheService
) {
    private val logger = logger()

    private companion object {
        const val REPLY_PREVIEW_LIMIT = 3
        const val COMMENT_THREAD_MAX_DEPTH = 50
    }

    // ===== 댓글 작성 =====

    suspend fun createComment(
        userId: Int,
        postId: Int,
        content: String,
        parentCommentId: Int? = null,
        mediaDraftIds: List<Int> = emptyList(),
        clientRequestId: String? = null
    ): CommentResponse {
        val trimmedContent = content.trim()

        SocialValidation.validateCommentContent(trimmedContent, mediaDraftIds.size)
        SocialValidation.validateClientRequestId(clientRequestId)

        // 같은 요청이 반복되면 만든 댓글을 그대로
        clientRequestId?.let { requestId ->
            query {
                commentRepository.findCommentByClientRequestId(userId, requestId)?.let { buildOwnCommentResponse(it) }
            }?.let { return it }
        }

        val created = query {
            val post = postRepository.findPostById(postId)
                ?: throw PostNotFoundException(Errors.Social.Post.POST_NOT_FOUND)

            if (blockedUserRepository.isBlockedEither(userId, post.userId)) {
                throw UserBlockedException(Errors.User.Block.USER_BLOCKED)
            }

            // 작성은 참여자 전용
            if (!postService.checkPostAccess(userId, post)) {
                throw ForbiddenException(Errors.Social.Comment.LOCKED_POST_COMMENT_DENIED)
            }

            val parentOwnerId = parentCommentId?.let { requireReplyTarget(it, postId, userId) }

            val createdComment = commentRepository.createComment(
                userId = userId,
                postId = postId,
                content = trimmedContent,
                parentCommentId = parentCommentId,
                clientRequestId = clientRequestId
            )

            postRepository.incrementCommentCount(postId)

            if (parentCommentId != null) {
                commentRepository.incrementRepliesCount(parentCommentId)
            }

            // 초안을 미디어 행으로 옮기고 초안은 지움
            val media = mediaDraftService.claimInTransaction(userId, MediaDraftTargetType.COMMENT, mediaDraftIds)
                .map { it.toPreparedMedia() }
            val mediaItems = media.mapIndexed { index, item ->
                createCommentMediaItem(createdComment.id.value, item, sortOrder = index).toMediaItemResponse()
            }

            val author = userRepository.findUserById(userId)?.toUserSummaryResponse()
                ?: throw UserNotFoundException(Errors.User.USER_NOT_FOUND)
            val response = createdComment.toCommentResponse(
                author = author,
                mediaItems = mediaItems,
                mentionIds = userRepository.findMentionIds(listOf(trimmedContent))
            )
            CreatedComment(response, parentOwnerId, post.userId, media)
        }

        launchCommentVideoTranscode(coroutineScope, videoProcessingService, fileUploadService, created.media)

        // 댓글 수가 담긴 포스트 상세 캐시
        cacheService.deletePattern(CacheKeys.Patterns.post(postId))
        // 내 목록 캐시의 옛 좋아요·댓글 수가 앱을 덮지 않게
        cacheService.deletePattern(CacheKeys.Patterns.userScoped(userId))

        launchCreatedNotifications(created, commenterId = userId)  // 커밋 후 알림 발송

        return created.response
    }

    // ===== 댓글 조회 =====

    /** 댓글 조상 체인 조회 */
    suspend fun getCommentThread(commentId: Int, currentUserId: Int? = null): List<CommentResponse> {
        return query {
            val target = commentRepository.findThreadCommentById(commentId, currentUserId)  // 딥링크 직접 진입용
                ?: throw CommentNotFoundException(Errors.Social.Comment.COMMENT_NOT_FOUND)

            if (postService.isSecretPostHiddenFrom(target.postId, currentUserId)) {
                throw CommentNotFoundException(Errors.Social.Comment.COMMENT_NOT_FOUND)
            }

            // target → root로 부모 체인 수집
            val chain = mutableListOf<CommentDao>()
            var current: CommentDao? = target
            var depth = 0
            while (current != null && depth < COMMENT_THREAD_MAX_DEPTH) {
                chain.add(0, current)
                current = current.parentCommentId?.let { commentRepository.findThreadCommentById(it, currentUserId) }
                depth++
            }

            val context = loadCommentContext(chain, currentUserId)
            chain.map { it.toCommentResponse(context) }
        }
    }

    suspend fun getPostComments(
        postId: Int,
        currentUserId: Int? = null,
        page: Int = 1,
        limit: Int = Constants.DEFAULT_PAGE_LIMIT,
        sort: CommentSortType = CommentSortType.POPULAR
    ): CommentListResponse {
        val (validPage, validLimit) = validatePaginationParams(page, limit)

        return query {
            // 비밀글은 비참여자에게 빈 목록
            if (postService.isSecretPostHiddenFrom(postId, currentUserId)) {
                return@query createPagedResponse(emptyList(), PaginationInfo(validPage, validLimit, 0))
            }

            val rootComments = commentRepository.findCommentsByPostId(postId, validPage, validLimit, sort, currentUserId)
            val totalCount = commentRepository.countCommentsByPostId(postId, currentUserId)

            val pagination = PaginationInfo(validPage, validLimit, totalCount)
            createPagedResponse(buildCommentListResponses(rootComments, currentUserId), pagination)
        }
    }

    suspend fun getCommentReplies(
        commentId: Int,
        currentUserId: Int? = null,
        page: Int = 1,
        limit: Int = Constants.DEFAULT_PAGE_LIMIT,
        sort: CommentSortType = CommentSortType.POPULAR
    ): CommentListResponse {
        val (validPage, validLimit) = validatePaginationParams(page, limit)

        return query {
            // 비밀글 댓글의 대댓글도 비참여자에게 빈 목록
            val parentComment = commentRepository.findThreadCommentById(commentId, currentUserId)
            if (parentComment != null && postService.isSecretPostHiddenFrom(parentComment.postId, currentUserId)) {
                return@query createPagedResponse(emptyList(), PaginationInfo(validPage, validLimit, 0))
            }

            val replies = commentRepository.findRepliesByCommentId(commentId, validPage, validLimit, sort, currentUserId)
            val totalCount = commentRepository.countRepliesByCommentId(commentId, currentUserId)

            val pagination = PaginationInfo(validPage, validLimit, totalCount)
            createPagedResponse(buildCommentListResponses(replies, currentUserId), pagination)
        }
    }

    /** 댓글·답글 목록 공통 조립 */
    private suspend fun buildCommentListResponses(
        comments: List<CommentDao>,
        currentUserId: Int?
    ): List<CommentResponse> {
        if (comments.isEmpty()) return emptyList()

        val repliesByParentId = commentRepository.findRepliesByParentIds(comments.map { it.id.value })
            .groupBy { it.parentCommentId ?: 0 }
        // 미리보기 답글만 일괄 조회
        val previewRepliesByParentId = repliesByParentId.mapValues { (_, list) -> list.take(REPLY_PREVIEW_LIMIT) }
        val context = loadCommentContext(comments + previewRepliesByParentId.values.flatten(), currentUserId)

        return comments.map { comment ->
            val replies = previewRepliesByParentId[comment.id.value] ?: emptyList()
            val moreReplyCount = ((repliesByParentId[comment.id.value]?.size ?: 0) - 1).coerceAtLeast(0)

            comment.toCommentResponse(
                context = context,
                firstReply = replies.firstOrNull()?.toCommentResponse(context),
                moreReplyCount = moreReplyCount,
                replyPreviewUsers = replies.drop(1).mapNotNull { context.users[it.userId]?.toUserPreviewResponse() }
            )
        }
    }

    // ===== 댓글 수정·삭제 =====

    suspend fun updateComment(
        commentId: Int,
        userId: Int,
        content: String
    ): CommentResponse {
        val trimmedContent = content.trim()

        return query {
            requireOwnedComment(  // 작성자만
                commentId = commentId,
                userId = userId,
                errorMessage = Errors.Social.Comment.COMMENT_UPDATE_PERMISSION_DENIED
            )
            SocialValidation.validateCommentContent(
                trimmedContent,
                CommentMediaDao.count(CommentMediaTable.commentId eq commentId).toInt()
            )

            val updatedComment = commentRepository.updateComment(commentId, trimmedContent)
                ?: throw CommentUpdateFailedException(Errors.Social.Comment.COMMENT_UPDATE_FAILED)

            buildOwnCommentResponse(updatedComment)
        }
    }

    /** 댓글 삭제와 미디어 회수, 답글이 남으면 삭제 자리로 */
    suspend fun deleteComment(commentId: Int, userId: Int) {
        val (postId, mediaAttachments) = query {
            // 작성자에게 보이는 블라인드 댓글도 삭제 대상
            val comment = CommentDao.findById(commentId)?.takeIf { it.isActive || it.isBlinded }
                ?: throw CommentNotFoundException(Errors.Social.Comment.COMMENT_NOT_FOUND)

            if (comment.userId != userId) {  // 작성자만
                throw ForbiddenException(Errors.Social.Comment.COMMENT_DELETE_PERMISSION_DENIED)
            }

            val postId = comment.postId
            val parentId = comment.parentCommentId
            val wasActive = comment.isActive  // 블라인드 댓글은 블라인드 때 개수에서 이미 뺌
            val wasInThread = wasActive || comment.isDeleted  // 블라인드 자리는 부모 답글 수에 남아 있음
            val keepsPlaceholder = commentRepository.hasThreadReplies(commentId)

            comment.isActive = false
            comment.isBlinded = false  // 작성자 화면에서도 사라짐
            comment.isDeleted = keepsPlaceholder

            // 댓글 수는 지운 1개만, 답글 수는 자리가 변할 때만
            if (wasActive) {
                postRepository.decrementCommentCount(postId)
            }
            if (parentId != null && wasInThread && !keepsPlaceholder) {
                commentRepository.decrementRepliesCount(parentId)
            }
            if (parentId != null && !wasInThread && keepsPlaceholder) {
                commentRepository.incrementRepliesCount(parentId)
            }
            if (!keepsPlaceholder) {
                commentRepository.removeEmptyPlaceholders(parentId)
            }

            // 원본 + 썸네일 수거
            val medias = CommentMediaDao.find { CommentMediaTable.commentId eq commentId }.toList()
            val urls = medias.flatMap { listOfNotNull(it.url, it.thumbnailUrl) }
            medias.forEach { it.delete() }
            postId to urls
        }

        fileUploadService.deleteByUrls(mediaAttachments)

        // 캐시 정리
        cacheService.deletePattern(CacheKeys.Patterns.post(postId))
        cacheService.deletePattern(CacheKeys.Patterns.userScoped(userId))
    }

    // ===== 사용자 댓글 스레드 =====

    suspend fun getUserCommentThreads(
        userId: Int,
        currentUserId: Int?,
        cursor: String? = null,
        limit: Int = Constants.DEFAULT_PAGE_LIMIT,
        sort: UserCommentSortType = UserCommentSortType.LATEST,
        contextType: PostContextType? = null
    ): UserCommentThreadsResponse {
        val validLimit = validateCursorLimit(limit)
        val pageCursor = PageCursor.decode(cursor)

        return query {
            // 블라인드 댓글은 본인 답글 탭에서만 노출
            val viewerId = currentUserId?.takeIf { it == userId }

            // 커서는 비밀글 스레드를 거르기 전 마지막 행 기준
            val (userComments, nextCursor) = commentRepository.findUserComments(
                userId = userId,
                cursor = pageCursor,
                limit = validLimit + 1,
                sort = sort,
                contextType = contextType,
                viewerId = viewerId
            ).toCursorPage(validLimit) { PageCursor.of(it.createdAt, it.id.value) }

            if (userComments.isEmpty()) {
                return@query CursorResponse(emptyList(), nextCursor = null, hasNext = false)
            }

            // 직계 부모 댓글만 조회
            val parentIds = userComments.mapNotNull { it.parentCommentId }.distinct()
            val parentComments = if (parentIds.isNotEmpty()) {
                commentRepository.findCommentsByIdsWithDeleted(parentIds)
            } else {
                emptyList()
            }
            val parentCommentMap = parentComments.associateBy { it.id.value }
            val allComments = userComments + parentComments

            val postIds = allComments.map { it.postId }.distinct()
            val posts = postRepository.findPostsByIdsWithDeleted(postIds)
            val postMap = posts.associateBy { it.id.value }

            val context = loadCommentContext(
                comments = allComments,
                currentUserId = currentUserId,
                extraUserIds = posts.flatMap { listOfNotNull(it.userId, it.creatorId) }
            )

            val postLikeStatusMap = if (currentUserId != null) {
                likeRepository.checkMultipleLikes(currentUserId, LikeType.POST, postIds)
            } else {
                emptyMap()
            }
            val postBookmarkStatusMap = if (currentUserId != null) {
                bookmarkRepository.checkMultipleBookmarks(currentUserId, BookmarkTargetType.POST, postIds)
            } else {
                emptyMap()
            }
            val postMediaItemsMap = batchLoadPostMediaItems(postIds)

            // 접근 권한 없으면 excerpt·미디어 제거
            val postAccessMap = postService.checkMultiplePostAccess(currentUserId, posts)

            val threads = userComments.mapNotNull { userComment ->
                val post = postMap[userComment.postId] ?: return@mapNotNull null

                val canAccessPost = postAccessMap[post.id.value] ?: false
                // 비밀글 스레드는 비참여자에게 완전 제외
                if (post.isSecret && !canAccessPost) return@mapNotNull null

                val parent = userComment.parentCommentId?.let { parentCommentMap[it] }
                val parentAuthor = parent?.let { context.findAuthor(it.userId) ?: return@mapNotNull null }
                val userCommentAuthor = context.findAuthor(userComment.userId) ?: return@mapNotNull null
                val postAuthor = context.findAuthor(post.userId) ?: return@mapNotNull null

                val parentResponse = if (parent != null && parentAuthor != null) {
                    val isOwnBlinded = parent.isBlinded && parent.userId == currentUserId
                    parent.toThreadCommentResponse(
                        context = context,
                        author = parentAuthor,
                        isProfileUser = parent.userId == userId,
                        isBlocked = parent.userId in context.blockedUserIds,
                        isDeleted = !parent.isActive && !isOwnBlinded
                    )
                } else {
                    null
                }
                val userCommentResponse = userComment.toThreadCommentResponse(
                    context = context,
                    author = userCommentAuthor,
                    replyTo = parentAuthor,
                    isProfileUser = true
                )

                CommentThreadResponse(
                    comments = listOfNotNull(parentResponse, userCommentResponse),
                    post = post.toCommentPostSummaryResponse(
                        author = postAuthor,
                        creator = post.creatorId?.let { context.findAuthor(it) },
                        mediaItems = postMediaItemsMap[post.id.value] ?: emptyList(),
                        isLiked = postLikeStatusMap[post.id.value] ?: false,
                        isBookmarked = postBookmarkStatusMap[post.id.value] ?: false,
                        canAccess = canAccessPost
                    )
                )
            }

            CursorResponse(threads, nextCursor, hasNext = nextCursor != null)
        }
    }

    // ===== 댓글 미디어 =====

    /** 미디어 포함 댓글 수정 */
    suspend fun updateCommentWithMedia(
        commentId: Int,
        userId: Int,
        content: String?,
        keepMediaIds: List<Int>?,
        newFiles: List<ByteArray>?,
        newContentTypes: List<String>?,
        reorder: List<Int>?
    ): CommentResponse {
        val mediaAttachmentsToDelete = mutableListOf<String>()
        var prepared: List<PreparedMedia> = emptyList()

        try {
            val finalContent = content?.trim()

            // 수정은 사진 파일 파트만
            val files = newFiles.orEmpty()
            val contentTypes = newContentTypes.orEmpty()
            validateImageParts(imageProcessingService, files, contentTypes, StorageConfig.FileSizeLimit.COMMENT)

            val (orderedKeepItemIds, contentToUse, deleteItemIds) = query {
                val comment = requireOwnedComment(  // 작성자만
                    commentId = commentId,
                    userId = userId,
                    errorMessage = Errors.Social.Comment.COMMENT_UPDATE_PERMISSION_DENIED
                )

                val currentItems = CommentMediaDao.find { CommentMediaTable.commentId eq commentId }
                    .orderBy(CommentMediaTable.sortOrder to SortOrder.ASC)
                    .toList()

                val plan = resolveMediaEditPlan(currentItems, keepMediaIds, reorder, files.size) { it.sortOrder }
                SocialValidation.validateCommentContent(finalContent ?: comment.content, plan.orderedKeepIds.size + files.size)

                // 원본 + 썸네일 수거
                mediaAttachmentsToDelete.addAll(
                    plan.deleteItems.flatMap { listOfNotNull(it.url, it.thumbnailUrl) }
                )

                Triple(
                    plan.orderedKeepIds,
                    finalContent ?: comment.content,
                    plan.deleteItems.map { it.id.value }
                )
            }

            prepared = prepareNewMedia(userId, files)

            val response = query {
                requireOwnedComment(
                    commentId = commentId,
                    userId = userId,
                    errorMessage = Errors.Social.Comment.COMMENT_UPDATE_PERMISSION_DENIED
                )

                val updatedComment = commentRepository.updateComment(commentId, contentToUse)
                    ?: throw CommentUpdateFailedException(Errors.Social.Comment.COMMENT_UPDATE_FAILED)

                orderedKeepItemIds.forEachIndexed { index, mediaId ->
                    val media = CommentMediaDao.findById(mediaId)
                        ?: throw InvalidInputException(Errors.Social.Media.KEEP_MEDIA_NOT_FOUND)
                    media.sortOrder = index
                }

                prepared.forEachIndexed { index, media ->
                    createCommentMediaItem(commentId, media, sortOrder = orderedKeepItemIds.size + index)
                }

                deleteItemIds.forEach { mediaId ->
                    CommentMediaDao.findById(mediaId)?.delete()
                }

                buildOwnCommentResponse(updatedComment)
            }

            fileUploadService.deleteByUrls(mediaAttachmentsToDelete)  // 커밋 후 구 파일 삭제

            return response
        } catch (e: Exception) {
            discardPreparedMedia(fileUploadService, prepared)  // 실패 시 신규 업로드분 롤백
            throw e
        }
    }

    /** 새 사진 순서대로 업로드·가공 */
    private suspend fun prepareNewMedia(userId: Int, files: List<ByteArray>): List<PreparedMedia> {
        val prepared = mutableListOf<PreparedMedia>()
        try {
            files.forEach { prepared += prepareImage(userId, it) }
        } catch (e: Exception) {
            discardPreparedMedia(fileUploadService, prepared)
            throw e
        }
        return prepared
    }

    private suspend fun prepareImage(userId: Int, bytes: ByteArray): PreparedMedia {
        // 원본 업로드 뒤 실패 방지로 파생물 먼저 생성
        val dimensions = imageProcessingService.extractImageDimensions(bytes)
        val display = imageProcessingService.generateDisplayImage(bytes)
        val url = fileUploadService.uploadCommentMedia(userId, bytes, imageProcessingService.imageExtensionForBytes(bytes))
        return PreparedMedia(
            type = MediaType.IMAGE,
            url = url,
            width = dimensions?.first,
            height = dimensions?.second,
            durationMs = null,
            thumbnailUrl = display?.let { runCatching { fileUploadService.uploadCommentThumbnail(userId, it) }.getOrNull() }
        )
    }

    // ===== 응답 조립 =====

    /** 댓글들의 작성자·좋아요·미디어 일괄 조회 */
    private suspend fun loadCommentContext(
        comments: List<CommentDao>,
        currentUserId: Int?,
        extraUserIds: Collection<Int> = emptyList()
    ): CommentContext {
        val userIds = (comments.map { it.userId } + extraUserIds).toSet()
        val commentIds = comments.map { it.id.value }

        return CommentContext(
            currentUserId = currentUserId,
            users = userRepository.findUsersByIds(userIds).associateBy { it.id.value },
            followStatus = currentUserId?.let { followRepository.checkMultipleFollowStatus(it, userIds) } ?: emptyMap(),
            likeStatus = currentUserId
                ?.let { likeRepository.checkMultipleLikes(it, LikeType.COMMENT, commentIds) }
                ?: emptyMap(),
            bookmarkStatus = currentUserId
                ?.let { bookmarkRepository.checkMultipleBookmarks(it, BookmarkTargetType.COMMENT, commentIds) }
                ?: emptyMap(),
            blockedUserIds = currentUserId?.let { blockedUserRepository.findBlockRelatedUserIds(it) } ?: emptySet(),
            mediaItems = batchLoadCommentMediaItems(commentIds),
            mentionIds = userRepository.findMentionIds(comments.map { it.content })
        )
    }

    /** 방금 쓰거나 고친 내 댓글 응답 */
    private suspend fun buildOwnCommentResponse(comment: CommentDao): CommentResponse {
        val commentId = comment.id.value
        val author = userRepository.findUserById(comment.userId)?.toUserSummaryResponse()
            ?: throw UserNotFoundException(Errors.User.USER_NOT_FOUND)

        return comment.toCommentResponse(
            author = author,
            isLiked = likeRepository.isLiked(comment.userId, LikeType.COMMENT, commentId),
            isBookmarked = bookmarkRepository.isBookmarked(comment.userId, BookmarkTargetType.COMMENT, commentId),
            mediaItems = batchLoadCommentMediaItems(listOf(commentId))[commentId] ?: emptyList(),
            mentionIds = userRepository.findMentionIds(listOf(comment.content))
        )
    }

    private fun CommentDao.toCommentResponse(
        context: CommentContext,
        firstReply: CommentResponse? = null,
        moreReplyCount: Int = 0,
        replyPreviewUsers: List<UserPreviewResponse> = emptyList()
    ): CommentResponse = toCommentResponse(
        author = context.findAuthor(userId) ?: throw UserNotFoundException(Errors.User.USER_NOT_FOUND),
        currentUserId = context.currentUserId,
        isLiked = context.likeStatus[id.value] ?: false,
        isBookmarked = context.bookmarkStatus[id.value] ?: false,
        isBlocked = userId in context.blockedUserIds,
        firstReply = firstReply,
        hasMoreReplies = moreReplyCount > 0,
        moreReplyCount = moreReplyCount,
        replyPreviewUsers = replyPreviewUsers,
        mediaItems = context.mediaItems[id.value] ?: emptyList(),
        mentionIds = context.mentionIds
    )

    private fun CommentDao.toThreadCommentResponse(
        context: CommentContext,
        author: UserSummaryResponse,
        isProfileUser: Boolean,
        replyTo: UserSummaryResponse? = null,
        isBlocked: Boolean = false,
        isDeleted: Boolean = false
    ): ThreadCommentResponse {
        val hideContent = isBlocked || isDeleted
        val visibleContent = if (hideContent) "" else content

        return ThreadCommentResponse(
            id = id.value,
            content = visibleContent,
            mentions = mentionsIn(visibleContent, context.mentionIds),
            mediaItems = if (hideContent) emptyList() else context.mediaItems[id.value] ?: emptyList(),
            author = author,
            replyTo = replyTo,
            createdAt = createdAt,
            likeCount = likeCount,
            replyCount = replyCount,
            isLiked = context.likeStatus[id.value] ?: false,
            isBookmarked = context.bookmarkStatus[id.value] ?: false,
            isProfileUser = isProfileUser,
            isBlocked = isBlocked,
            isDeleted = isDeleted,
            isBlinded = isBlinded
        )
    }

    private fun PostDao.toCommentPostSummaryResponse(
        author: UserSummaryResponse,
        creator: UserSummaryResponse?,
        mediaItems: List<MediaItemResponse>,
        isLiked: Boolean,
        isBookmarked: Boolean,
        canAccess: Boolean
    ): CommentPostSummaryResponse {
        // HIDDEN은 삭제와 구분해 표기
        val isHidden = !isActive && status == PostStatus.HIDDEN
        val hideContent = !isActive || !canAccess

        return CommentPostSummaryResponse(
            id = id.value,
            contextType = contextType,
            excerpt = if (hideContent) "" else content,
            mediaItems = if (hideContent) emptyList() else mediaItems,
            author = author,
            creator = creator,
            likeCount = if (isActive) likeCount else 0,
            commentCount = if (isActive) commentCount else 0,
            isLiked = isActive && isLiked,
            isBookmarked = isActive && isBookmarked,
            isDeleted = !isActive && !isHidden,
            isHidden = isHidden,
            requiredTier = requiredTier,
            isSecret = isSecret,
            canAccess = canAccess,
            createdAt = createdAt
        )
    }

    // ===== 작성 알림 =====

    private fun launchCreatedNotifications(created: CreatedComment, commenterId: Int) {
        coroutineScope.launch {
            try {
                sendCommentOrReplyNotification(created, commenterId)
                sendMentionNotifications(created, commenterId)
            } catch (e: Exception) {
                logger.error("댓글 알림 전송 실패: commentId={}, error={}", created.response.id, e.message, e)
            }
        }
    }

    private suspend fun sendCommentOrReplyNotification(created: CreatedComment, commenterId: Int) {
        val comment = created.response
        val parentOwnerId = created.parentCommentOwnerId

        if (comment.parentCommentId != null && parentOwnerId != null) {
            val canViewContent = query {
                postRepository.findPostById(comment.postId)?.let { postService.checkPostAccess(parentOwnerId, it) } == true
            }
            notificationSender.sendReplyNotification(
                commentOwnerId = parentOwnerId,
                replierId = commenterId,
                postId = comment.postId,
                commentId = comment.id,
                parentCommentId = comment.parentCommentId,
                content = comment.content,
                canViewContent = canViewContent
            )
        } else {
            notificationSender.sendCommentNotification(
                postOwnerId = created.postOwnerId,
                commenterId = commenterId,
                postId = comment.postId,
                commentId = comment.id,
                content = comment.content
            )
        }
    }

    private suspend fun sendMentionNotifications(created: CreatedComment, commenterId: Int) {
        val comment = created.response
        val mentions = extractMentions(comment.content)
        if (mentions.isEmpty()) return

        // 답글·댓글 알림을 이미 받은 사람은 언급 알림 중복 제외
        val alreadyNotifiedId = created.parentCommentOwnerId ?: created.postOwnerId
        val mentionTargets = query {
            val post = postRepository.findPostById(comment.postId)
            val blockRelatedUserIds = blockedUserRepository.findBlockRelatedUserIds(commenterId)

            userRepository.findUsersByUsernames(mentions)
                .map { it.id.value }
                .filter { it != commenterId && it != alreadyNotifiedId && it !in blockRelatedUserIds }
                // 글에 접근 못 하는 대상에겐 본문 미리보기 숨김
                .map { it to (post != null && postService.checkPostAccess(it, post)) }
        }

        mentionTargets.forEach { (mentionedUserId, canViewContent) ->
            notificationSender.sendMentionNotification(
                mentionedUserId = mentionedUserId,
                mentionerId = commenterId,
                postId = comment.postId,
                commentId = comment.id,
                content = comment.content,
                canViewContent = canViewContent
            )
        }
    }

    // ===== 권한 확인 =====

    /** 답글을 달 수 있는 부모 댓글의 작성자 */
    private suspend fun requireReplyTarget(parentCommentId: Int, postId: Int, userId: Int): Int {
        val parentComment = commentRepository.findCommentById(parentCommentId)
            ?: throw CommentNotFoundException(Errors.Social.Comment.PARENT_COMMENT_NOT_FOUND)

        if (parentComment.postId != postId) {
            throw InvalidInputException(Errors.Social.Comment.INVALID_PARENT_COMMENT)
        }

        if (blockedUserRepository.isBlockedEither(userId, parentComment.userId)) {
            throw UserBlockedException(Errors.User.Block.USER_BLOCKED)
        }

        return parentComment.userId
    }

    private suspend fun requireOwnedComment(
        commentId: Int,
        userId: Int,
        errorMessage: String
    ) = commentRepository.findCommentById(commentId)
        ?.also { comment ->
            if (comment.userId != userId) {
                throw ForbiddenException(errorMessage)
            }
        }
        ?: throw CommentNotFoundException(Errors.Social.Comment.COMMENT_NOT_FOUND)

    /** 생성 트랜잭션 결과 */
    private data class CreatedComment(
        val response: CommentResponse,
        val parentCommentOwnerId: Int?,
        val postOwnerId: Int,
        val media: List<PreparedMedia>
    )

    /** 댓글 응답에 붙는 작성자·좋아요·미디어 */
    private class CommentContext(
        val currentUserId: Int?,
        val users: Map<Int, UserDao>,
        val followStatus: Map<Int, Boolean>,
        val likeStatus: Map<Int, Boolean>,
        val bookmarkStatus: Map<Int, Boolean>,
        val blockedUserIds: Set<Int>,
        val mediaItems: Map<Int, List<MediaItemResponse>>,
        val mentionIds: Map<String, Int>
    ) {
        fun findAuthor(userId: Int): UserSummaryResponse? =
            users[userId]?.toUserSummaryResponse(isFollowing = followStatus[userId])
    }
}
