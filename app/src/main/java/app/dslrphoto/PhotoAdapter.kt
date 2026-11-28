package app.dslrphoto

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.dslrphoto.databinding.ItemPhotoBinding
import app.dslrphoto.ptp.PhotoItem
import app.dslrphoto.ptp.PhotoType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PhotoAdapter(
    private val scope: CoroutineScope,
    private val selection: SelectionState<Int>,
    private val loadThumb: suspend (PhotoItem) -> Bitmap?,
    private val onClick: (PhotoItem) -> Unit,
    private val onLongClick: (PhotoItem) -> Unit,
) : ListAdapter<PhotoItem, PhotoAdapter.VH>(Diff) {

    var selectionMode = false

    /** Dipanggil setelah pilihan berubah; hanya menggambar ulang tanda centang. */
    fun refreshSelection() = notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)

    inner class VH(val b: ItemPhotoBinding) : RecyclerView.ViewHolder(b.root) {
        var job: Job? = null

        fun bindSelection(item: PhotoItem) {
            val selected = selection.isSelected(item.handle)
            b.dim.visibility = if (selected) View.VISIBLE else View.GONE
            b.check.visibility = if (selectionMode) View.VISIBLE else View.GONE
            b.check.setImageResource(if (selected) R.drawable.ic_check_filled else R.drawable.ic_check_empty)
        }

        fun bind(item: PhotoItem) {
            b.label.text = when (item.type) {
                PhotoType.RAW -> "RAW · ${item.extension.uppercase()}"
                PhotoType.JPG -> "JPG"
                PhotoType.OTHER -> item.extension.uppercase()
            }
            b.img.setImageBitmap(null)
            job?.cancel()
            job = scope.launch { b.img.setImageBitmap(loadThumb(item)) }
            b.root.setOnClickListener { onClick(item) }
            b.root.setOnLongClickListener { onLongClick(item); true }
            bindSelection(item)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemPhotoBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) holder.bindSelection(getItem(position))
        else super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: VH) {
        holder.job?.cancel()
        super.onViewRecycled(holder)
    }

    private object Diff : DiffUtil.ItemCallback<PhotoItem>() {
        override fun areItemsTheSame(a: PhotoItem, b: PhotoItem) = a.handle == b.handle
        override fun areContentsTheSame(a: PhotoItem, b: PhotoItem) = a == b
    }

    companion object {
        private const val PAYLOAD_SELECTION = "selection"
    }
}
