/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android.viewmodel

import android.os.Parcel
import android.os.Parcelable
import androidx.databinding.BaseObservable
import androidx.databinding.Bindable
import com.wireguard.android.BR
import com.wireguard.android.model.OnDemandRules
import com.wireguard.android.model.OnDemandRules.SsidMode

class OnDemandProxy : BaseObservable, Parcelable {
    @get:Bindable
    var mobileData = false
        set(value) {
            field = value
            notifyPropertyChanged(BR.mobileData)
        }

    @get:Bindable
    var wifi = false
        set(value) {
            field = value
            notifyPropertyChanged(BR.wifi)
        }

    @get:Bindable
    var ssidMode = SsidMode.ANY
        set(value) {
            field = value
            notifyPropertyChanged(BR.ssidMode)
        }

    @get:Bindable
    var ssids: String = ""
        set(value) {
            field = value
            notifyPropertyChanged(BR.ssids)
        }

    private constructor(parcel: Parcel) {
        mobileData = parcel.readInt() != 0
        wifi = parcel.readInt() != 0
        ssidMode = SsidMode.valueOf(parcel.readString() ?: SsidMode.ANY.name)
        ssids = parcel.readString() ?: ""
    }

    constructor(other: OnDemandRules) {
        mobileData = other.mobileData
        wifi = other.wifi
        ssidMode = other.ssidMode
        ssids = other.ssids.joinToString("\n")
    }

    constructor()

    override fun describeContents() = 0

    fun resolve() = OnDemandRules(mobileData, wifi, ssidMode, OnDemandRules.parseSsids(ssids))

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(if (mobileData) 1 else 0)
        dest.writeInt(if (wifi) 1 else 0)
        dest.writeString(ssidMode.name)
        dest.writeString(ssids)
    }

    private class OnDemandProxyCreator : Parcelable.Creator<OnDemandProxy> {
        override fun createFromParcel(parcel: Parcel): OnDemandProxy {
            return OnDemandProxy(parcel)
        }

        override fun newArray(size: Int): Array<OnDemandProxy?> {
            return arrayOfNulls(size)
        }
    }

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<OnDemandProxy> = OnDemandProxyCreator()
    }
}
