/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2017-2018 Mario Danic <mario@lovelyhq.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.utils.singletons;

import android.util.Log;

import com.nextcloud.talk.data.user.model.User;

public class ApplicationWideCurrentRoomHolder {

    public static final String TAG = "ApplicationWideCurrentRoomHolder";
    private static final ApplicationWideCurrentRoomHolder holder = new ApplicationWideCurrentRoomHolder();
//    private String currentRoomId = "";
    private String currentRoomToken = "";
    private User userInRoom = new User();
    private boolean inCall = false;
    private boolean isDialing = false;
    private String session = "";
    // 本机已点击接听某房间来电的标记，用于阻止响铃状态机在对方随后挂断时误弹“未接来电”
    private String answeredLocallyRoomToken = "";

    private Long callStartTime = null;

    public static ApplicationWideCurrentRoomHolder getInstance() {
        return holder;
    }

    public void clear() {
        Log.d(TAG, "ApplicationWideCurrentRoomHolder was cleared");
//        currentRoomId = "";
        userInRoom = new User();
        inCall = false;
        isDialing = false;
        currentRoomToken = "";
        session = "";
        answeredLocallyRoomToken = "";
    }

    public String getCurrentRoomToken() {
        return currentRoomToken;
    }

    public void setCurrentRoomToken(String currentRoomToken) {
        this.currentRoomToken = currentRoomToken;
    }

//    public String getCurrentRoomId() {
//        return currentRoomId;
//    }
//
//    public void setCurrentRoomId(String currentRoomId) {
//        this.currentRoomId = currentRoomId;
//    }

    public User getUserInRoom() {
        return userInRoom;
    }

    public void setUserInRoom(User userInRoom) {
        this.userInRoom = userInRoom;
    }

    public boolean isInCall() {
        return inCall;
    }

    public void setInCall(boolean inCall) {
        this.inCall = inCall;
    }

    public boolean isDialing() {
        return isDialing;
    }

    public void setDialing(boolean dialing) {
        isDialing = dialing;
    }

    public String getSession() {
        return session;
    }

    public void setSession(String session) {
        this.session = session;
    }

    public Long getCallStartTime() {
        return callStartTime;
    }

    public void setCallStartTime(Long callStartTime) {
        this.callStartTime = callStartTime;
    }

    public String getAnsweredLocallyRoomToken() {
        return answeredLocallyRoomToken;
    }

    public void setAnsweredLocallyRoomToken(String answeredLocallyRoomToken) {
        this.answeredLocallyRoomToken = answeredLocallyRoomToken;
    }
}
