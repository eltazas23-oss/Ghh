package com.aistudio.gestocam.vnxrkq.ui.screens.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aistudio.gestocam.vnxrkq.R
import com.aistudio.gestocam.vnxrkq.data.GesturePreferencesRepository
import com.aistudio.gestocam.vnxrkq.model.GestureType
import com.aistudio.gestocam.vnxrkq.ui.components.icon
import com.aistudio.gestocam.vnxrkq.ui.screens.LiquidGlassCard

@Composable
internal fun GuideScreenContent(useTwoColumns: Boolean = false) {
  val gestures = GestureType.MINIMALIST_ACTIVE
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.gesture_guide_title),
          style = MaterialTheme.typography.titleSmall,
        )
        Text(
          text = stringResource(R.string.gesture_guide_subtitle),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      LiquidGlassCard(
        modifier = Modifier.fillMaxWidth().testTag("gesture_guide_card"),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(14.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          if (useTwoColumns) {
            val rows = gestures.chunked(2)
            rows.forEach { pair ->
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                pair.forEach { gesture ->
                  Box(modifier = Modifier.weight(1f)) {
                    GestureReferenceRow(gesture = gesture)
                  }
                }
                if (pair.size == 1) {
                  Spacer(modifier = Modifier.weight(1f))
                }
              }
            }
          } else {
            gestures.forEachIndexed { index, gesture ->
              GestureReferenceRow(gesture = gesture)
              if (index < gestures.lastIndex) {
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
              }
            }
          }
        }
      }
    }

    Column(
      modifier = Modifier.fillMaxWidth().testTag("wand_guide_card"),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(text = "Puntero con el índice", style = MaterialTheme.typography.titleSmall)
        Text(
          text = "En Automático o Solo puntero",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        WandMicroHintCard(
          title = "1 dedo",
          detail = "Mueve el puntero",
          modifier = Modifier.weight(1f),
        )
        WandMicroHintCard(
          title = "2 dedos",
          detail = "Clic rápido",
          modifier = Modifier.weight(1f),
        )
        WandMicroHintCard(
          title = "Palma abierta",
          detail = "Scroll, atrás (←) y adelante (→)",
          modifier = Modifier.weight(1f),
        )
      }
    }

    Column(
      modifier = Modifier.fillMaxWidth().testTag("modes_guide_card"),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(text = "Modos", style = MaterialTheme.typography.titleSmall)
      LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          ModeGuideRow(
            title = "Automático",
            detail =
              "Usa los 5 gestos; apunta con el índice para usar el puntero (palma abierta para arrastrar) y vuelve tras 1 s sin apuntar o al cerrar el puño.",
          )
          HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
          ModeGuideRow(
            title = "Solo puntero",
            detail = "Mantiene el puntero activo siempre que vea tu mano y pausa los 5 gestos.",
          )
          HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
          ModeGuideRow(
            title = "Solo gestos",
            detail = "Usa únicamente los 5 gestos rápidos sin mostrar puntero.",
          )
          HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
          ModeGuideRow(
            title = "Usar fuera de la app",
            detail = "Mantiene el detector activo al abrir otras apps.",
          )
        }
      }
    }
  }
}

@Composable
internal fun WandMicroHintCard(
  title: String,
  detail: String,
  modifier: Modifier = Modifier,
) {
  LiquidGlassCard(modifier = modifier) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) {
      Text(text = title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = detail,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
internal fun ModeGuideRow(title: String, detail: String) {
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(text = title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    Text(
      text = detail,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
internal fun GestureReferenceRow(gesture: GestureType) {
  val action = GesturePreferencesRepository.defaultActionFor(gesture)
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .padding(vertical = 3.dp)
        .testTag("gesture_guide_row_${gesture.name.lowercase()}"),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Surface(
      color = Color.White.copy(alpha = 0.06f),
      shape = CircleShape,
      border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
      modifier = Modifier.size(36.dp),
    ) {
      Box(contentAlignment = Alignment.Center) {
        Icon(
          imageVector = gesture.icon(),
          contentDescription = null,
          tint = Color(0xFFE8E6E0),
          modifier = Modifier.size(18.dp),
        )
      }
    }
    Spacer(modifier = Modifier.width(12.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = action.displayName,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = gesture.description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
