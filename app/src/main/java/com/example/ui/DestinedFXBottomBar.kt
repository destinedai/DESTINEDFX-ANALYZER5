package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.TextSecondary

@Composable
fun DestinedFXBottomBar(
    selectedScreen: DestinedFXScreen?,
    onSelect: (DestinedFXScreen) -> Unit,
) {
    Surface(
        color = DarkSurface,
        tonalElevation = 0.dp,
        shadowElevation = 12.dp,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .navigationBarsPadding()
            .border(BorderStroke(1.dp, CardBorder.copy(alpha = 0.8f)))
            .testTag("bottom_bar"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DestinedFXScreen.primaryScreens.forEach { screen ->
                val isSelected = selectedScreen == screen
                Column(
                    modifier = Modifier.weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) ElectricCyan.copy(alpha = 0.12f) else Color.Transparent)
                        .border(
                            BorderStroke(1.dp, if (isSelected) ElectricCyan.copy(alpha = 0.7f) else Color.Transparent),
                            RoundedCornerShape(10.dp),
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { onSelect(screen) },
                        )
                        .testTag(screen.tag)
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 2.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        screen.icon,
                        contentDescription = localizedScreenTitle(screen),
                        tint = if (isSelected) ElectricCyan else TextSecondary,
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        text = localizedScreenTitle(screen),
                        maxLines = 1,
                        fontSize = 10.sp,
                        fontWeight = if (isSelected) FontWeight.Black else FontWeight.Medium,
                        color = if (isSelected) ElectricCyan else TextSecondary,
                    )
                }
            }
        }
    }
}
