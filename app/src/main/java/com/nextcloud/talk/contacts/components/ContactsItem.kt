/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Sowjanya Kota <sowjanya.kch@gmail.com>
 * SPDX-FileCopyrightText: 2025 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.nextcloud.talk.contacts.components

import android.content.Context
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.nextcloud.talk.R
import com.nextcloud.talk.contacts.CompanionClass
import com.nextcloud.talk.contacts.ContactsViewModel
import com.nextcloud.talk.models.json.autocomplete.AutocompleteUser

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ContactsItem(contacts: List<AutocompleteUser>, contactsViewModel: ContactsViewModel, context: Context) {
    // 添加华钦门户分组，修改数据分组及排序 modify by ray on 2026/01/30
    val portalTitle = context.getString(R.string.clps_portal)
    // 新增参与者模式：不显示华钦门户分组（防御性过滤，避免 VM 复用时的缓存串数据） add by ray
    val isAddParticipants by contactsViewModel.isAddParticipantsView.collectAsState()
    val visibleContacts = if (isAddParticipants) {
        contacts.filterNot { it.source == "portal" }
    } else {
        contacts
    }
    // 分组结果按数据缓存，避免每次重组重复计算 add by ray
    val groupedContacts: Map<String, List<AutocompleteUser>> =
        remember(visibleContacts, isAddParticipants, portalTitle) {
            groupContactsByHeader(visibleContacts, portalTitle)
        }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth(),
        contentPadding = PaddingValues(
            top = 10.dp,
            bottom = 40.dp,
            start = 10.dp,
            end = 10.dp
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        groupedContacts.forEach { (initial, contactsForInitial) ->
            stickyHeader {
                Column {
                    Surface(Modifier.fillParentMaxWidth()) {
                        Header(initial)
                    }
                    HorizontalDivider(thickness = 0.1.dp, color = Color.Black)
                }
            }
            items(contactsForInitial) { contact ->
                ContactItemRow(
                    contact = contact,
                    contactsViewModel = contactsViewModel,
                    context = context
                )
                Log.d(CompanionClass.TAG, "Contacts:$contact")
            }
            if (initial == portalTitle) {
                item {
                    HorizontalDivider(
                        modifier = Modifier.fillMaxWidth(),
                        thickness = 1.dp,
                        color = Color(context.resources.getColor(R.color.border_color, context.theme))
                    )
                }
            }
        }
    }
}

/**
 * 按分组头对联系人分组并排序：华钦门户全称排最前，其余按分组头字母/类型升序。
 * 提取为独立函数并显式声明返回类型，避免 remember lambda 内的泛型推断问题。
 */
private fun groupContactsByHeader(
    contacts: List<AutocompleteUser>,
    portalTitle: String
): Map<String, List<AutocompleteUser>> {
    val grouped: Map<String, List<AutocompleteUser>> = contacts.groupBy { contact ->
        when (contact.source) {
            // portal 显示全称并排在最前面
            "portal" -> portalTitle
            "users" -> contact.label?.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            // source 可能为 null，补 elvis 兜底保证分组 key 非空 add by ray
            else -> contact.source?.replaceFirstChar { actorType ->
                actorType.uppercase()
            } ?: ""
        }
    }
    return grouped.toSortedMap(
        compareBy<String> { key ->
            // 将 "Portal" 排在最前面
            if (key == portalTitle) "0" else key
        }
    )
}
