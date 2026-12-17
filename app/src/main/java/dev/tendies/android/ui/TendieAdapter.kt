package dev.tendies.android.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import dev.tendies.android.R
import dev.tendies.android.caml.TendiesPackage

class TendieAdapter(
    private val onSelect: (TendiesPackage) -> Unit,
    private val onLongPress: (TendiesPackage) -> Unit
) : RecyclerView.Adapter<TendieAdapter.VH>() {

    private var items: List<TendiesPackage> = emptyList()
    private var activeId: String? = null

    fun submitList(list: List<TendiesPackage>, active: String?) {
        items = list
        activeId = active
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_tendie, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position], items[position].id == activeId)
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val card: MaterialCardView = view.findViewById(R.id.cardTendie)
        private val thumb: ImageView = view.findViewById(R.id.imgThumb)
        private val title: TextView = view.findViewById(R.id.tvTitle)

        fun bind(pkg: TendiesPackage, isActive: Boolean) {
            title.text = pkg.displayName
            card.strokeWidth = if (isActive) 6 else 2
            card.strokeColor = if (isActive) 0xFF0A84FF.toInt() else 0xFF2C2C2E.toInt()

            val thumbFile = pkg.thumbnailPath
            if (thumbFile != null && thumbFile.exists()) {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                thumb.setImageBitmap(BitmapFactory.decodeFile(thumbFile.absolutePath, opts))
            } else {
                thumb.setImageDrawable(null)
            }

            card.setOnClickListener { onSelect(pkg) }
            card.setOnLongClickListener {
                onLongPress(pkg)
                true
            }
        }
    }
}
