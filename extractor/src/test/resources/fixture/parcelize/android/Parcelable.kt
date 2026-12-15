package android.os

class Parcel

interface Parcelable {
  fun describeContents(): Int

  fun writeToParcel(dest: Parcel, flags: Int)
}
