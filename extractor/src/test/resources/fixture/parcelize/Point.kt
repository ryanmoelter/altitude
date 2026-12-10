package fixture.parcelize

import android.os.Parcel
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
class Point(val x: Int, val y: Int) : Parcelable

fun write(point: Point, parcel: Parcel): Int {
  point.writeToParcel(parcel, 0)
  return point.describeContents() + point.x
}
