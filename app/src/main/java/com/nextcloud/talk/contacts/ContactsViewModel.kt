/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Sowjanya Kota <sowjanya.kch@gmail.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.nextcloud.talk.contacts

import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.models.json.autocomplete.AutocompleteUser
import com.nextcloud.talk.models.json.clps.portal.PortalOCS
import com.nextcloud.talk.models.json.conversations.Conversation
import com.nextcloud.talk.utils.database.user.CurrentUserProviderOld
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import com.nextcloud.talk.utils.DeviceUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

class ContactsViewModel @Inject constructor(
    private val repository: ContactsRepository,
    private val currentUserProvider: CurrentUserProviderOld
) : ViewModel() {

    private val _contactsViewState = MutableStateFlow<ContactsUiState>(ContactsUiState.None)
    val contactsViewState: StateFlow<ContactsUiState> = _contactsViewState
    private val _roomViewState = MutableStateFlow<RoomUiState>(RoomUiState.None)
    val roomViewState: StateFlow<RoomUiState> = _roomViewState
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery
    private val shareTypes: MutableList<String> = mutableListOf(ShareType.User.shareType)
    val shareTypeList: List<String> = shareTypes
    private val _isSearchActive = MutableStateFlow(false)
    val isSearchActive: StateFlow<Boolean> = _isSearchActive
    private val selectedParticipants = MutableStateFlow<List<AutocompleteUser>>(emptyList())
    val selectedParticipantsList: StateFlow<List<AutocompleteUser>> = selectedParticipants.asStateFlow()
    private val _isAddParticipantsView = MutableStateFlow(false)
    val isAddParticipantsView: StateFlow<Boolean> = _isAddParticipantsView

    private val _enableAddButton = MutableStateFlow(false)
    val enableAddButton: StateFlow<Boolean> = _enableAddButton

    @Suppress("PropertyName")
    private val _selectedContacts = MutableStateFlow<List<AutocompleteUser>>(emptyList())

    @Suppress("PropertyName")
    private val _clickAddButton = MutableStateFlow(false)

    private var hideAlreadyAddedParticipants: Boolean = false

    private var currentUser: User = currentUserProvider.currentUser.blockingGet()
    private val _portals = MutableLiveData<PortalOCS>()
    private var portals: LiveData<PortalOCS> = _portals

    // TODO RAY 这里被去掉了？ 2026/03/25
    // init {
    //     getContactsFromSearchParams()
    // }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun modifyClickAddButton(value: Boolean) {
        _clickAddButton.value = value
    }

    fun selectContact(contact: AutocompleteUser) {
        val updatedParticipants = selectedParticipants.value + contact
        selectedParticipants.value = updatedParticipants
        _selectedContacts.value = _selectedContacts.value + contact
    }

    fun updateAddButtonState() {
        _enableAddButton.value = _selectedContacts.value.isNotEmpty()
    }

    fun deselectContact(contact: AutocompleteUser) {
        val updatedParticipants = selectedParticipants.value - contact
        selectedParticipants.value = updatedParticipants
        _selectedContacts.value = _selectedContacts.value - contact
    }

    fun updateSelectedParticipants(participants: List<AutocompleteUser>) {
        selectedParticipants.value = participants
    }
    fun setSearchActive(searchState: Boolean) {
        _isSearchActive.value = searchState
    }

    fun updateShareTypes(value: List<String>) {
        // 幂等：重复调用不再累积重复项 add by ray
        value.forEach { type ->
            if (!shareTypes.contains(type)) {
                shareTypes.add(type)
            }
        }
    }

    fun updateIsAddParticipants(value: Boolean) {
        _isAddParticipantsView.value = value
    }

    fun hideAlreadyAddedParticipants(value: Boolean) {
        hideAlreadyAddedParticipants = value
    }

    private var contactsJob: Job? = null

    @Suppress("Detekt.TooGenericExceptionCaught")
    fun getContactsFromSearchParams(query: String = "") {
        _contactsViewState.value = ContactsUiState.Loading
        // 取消上一个未完成的请求，避免重复触发/搜索连击产生并发请求 add by ray
        contactsJob?.cancel()
        contactsJob = viewModelScope.launch {
            try {
                val contacts = repository.getContacts(
                    currentUser,
                    if (query != "") query else searchQuery.value,
                    shareTypeList
                )
                val contactsList: MutableList<AutocompleteUser>? = contacts.ocs!!.data?.toMutableList()

                if (hideAlreadyAddedParticipants && !_clickAddButton.value) {
                    contactsList?.removeAll(selectedParticipants.value)
                }
                if (_clickAddButton.value) {
                    contactsList?.removeAll(selectedParticipants.value)
                    contactsList?.addAll(_selectedContacts.value)
                }

                // 新增参与者模式：不调用门户接口、不注入门户项 add by ray
                if (!_isAddParticipantsView.value && _portals.value == null) {
                    val lang = DeviceUtils.getDeviceLanguage()
                    Log.e("Ray", lang)
                    // fix: portal 获取失败，不影响使用 by ray on 2026/03/24
                    try {
                        _portals.value = repository.getPortals(currentUser, lang)

                        portals = _portals
                        portals.value?.ocs?.data?.forEach { it ->
                            run {
                                val testPortal = AutocompleteUser(
                                    it.sa_id.toString(),
                                    it.sa_mob_name,
                                    "portal",
                                    it
                                )
                                contactsList?.add(testPortal)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("Ray", "Failed to fetch portals", e)
                    }
                }

                _contactsViewState.value = ContactsUiState.Success(contactsList)
            } catch (exception: CancellationException) {
                // 被新请求取消时直接退出，不污染状态 add by ray
                throw exception
            } catch (exception: Exception) {
                _contactsViewState.value = ContactsUiState.Error(exception.message ?: "")
            }
        }
    }

    @Suppress("Detekt.TooGenericExceptionCaught")
    suspend fun getBlockingContactsFromSearchParams(query: String = "") =
        withContext(Dispatchers.IO) {
            _contactsViewState.value = ContactsUiState.Loading
            try {
                val contacts = repository.getContacts(
                    currentUser,
                    if (query != "") query else searchQuery.value,
                    shareTypeList
                )
                val contactsList: MutableList<AutocompleteUser>? = contacts.ocs!!.data?.toMutableList()

                if (hideAlreadyAddedParticipants && !_clickAddButton.value) {
                    contactsList?.removeAll(selectedParticipants.value)
                }
                if (_clickAddButton.value) {
                    contactsList?.removeAll(selectedParticipants.value)
                    contactsList?.addAll(_selectedContacts.value)
                }
                _contactsViewState.value = ContactsUiState.Success(contactsList)
            } catch (exception: Exception) {
                _contactsViewState.value = ContactsUiState.Error(exception.message ?: "")
                if (exception is CancellationException) {
                    throw exception
                }
            }
        }

    @Suppress("Detekt.TooGenericExceptionCaught")
    fun createRoom(roomType: String, sourceType: String?, userId: String, conversationName: String?) {
        viewModelScope.launch {
            try {
                val room = repository.createRoom(
                    currentUser,
                    roomType,
                    sourceType,
                    userId,
                    conversationName
                )

                val conversation: Conversation? = room.ocs?.data
                _roomViewState.value = RoomUiState.Success(conversation)
            } catch (exception: Exception) {
                _roomViewState.value = RoomUiState.Error(exception.message ?: "")
            }
        }
    }

    fun getImageUri(avatarId: String, requestBigSize: Boolean): String =
        repository.getImageUri(
            currentUser,
            avatarId,
            requestBigSize
        )

    sealed class ContactsUiState {
        data object None : ContactsUiState()
        data object Loading : ContactsUiState()
        data class Success(val contacts: List<AutocompleteUser>?) : ContactsUiState()
        data class Error(val message: String) : ContactsUiState()
    }

    sealed class RoomUiState {
        data object None : RoomUiState()
        data class Success(val conversation: Conversation?) : RoomUiState()
        data class Error(val message: String) : RoomUiState()
    }
}
