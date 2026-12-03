package com.arbelonson.ozen

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** The brand's indigo, the app icon's background (see res/values/colors.xml). */
val MarlaaIndigo = Color(0xFF2E4FE0)

/**
 * The MARLAA mark and name over the captions, as in the design: the app
 * icon's stacked name on its indigo square, then the name in capitals.
 * Decoration only, so a screen reader skips it.
 */
@Composable
fun MarlaaHeader(look: CaptionTheme, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 4.dp).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(MarlaaIndigo)) {
            Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.fillMaxSize())
        }
        Text("MARLAA", color = look.text, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.12.em)
    }
}

/**
 * What the conversation is about now, as Gemini last said (see
 * `CaptionRefiner`): one line under the name, in the spoken language, so a
 * glance tells her what is being talked about.
 */
@Composable
fun TopicLine(topic: String, look: CaptionTheme, modifier: Modifier = Modifier) {
    val card = if (look.isLight) Color(0xFFEEF2FF) else Color(0xFF1E2A55)
    val ink = if (look.isLight) Color(0xFF1A2E8F) else Color(0xFFD5DDFF)
    Row(
        modifier.fillMaxWidth().background(card, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Forum, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        Text(topic, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
