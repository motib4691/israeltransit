package il.co.israeltransit.offline.maps

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.maps.MapLibreMap

@Composable
fun TransitMapControls(
    map: MapLibreMap?,
    modifier: Modifier = Modifier
) {
    val iconColor = if (map != null) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }

    Surface(
        modifier = modifier.width(46.dp),
        shape = RoundedCornerShape(23.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        shadowElevation = 5.dp,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clickable(enabled = map != null) {
                        map?.animateCamera(CameraUpdateFactory.zoomIn())
                    },
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val stroke = 2.2.dp.toPx()
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val half = size.width * 0.36f
                    drawLine(
                        color = iconColor,
                        start = Offset(cx - half, cy),
                        end = Offset(cx + half, cy),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = iconColor,
                        start = Offset(cx, cy - half),
                        end = Offset(cx, cy + half),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.width(26.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clickable(enabled = map != null) {
                        map?.animateCamera(CameraUpdateFactory.zoomOut())
                    },
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val stroke = 2.2.dp.toPx()
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val half = size.width * 0.36f
                    drawLine(
                        color = iconColor,
                        start = Offset(cx - half, cy),
                        end = Offset(cx + half, cy),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}
