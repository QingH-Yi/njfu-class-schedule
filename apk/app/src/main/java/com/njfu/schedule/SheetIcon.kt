package com.njfu.schedule

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class SheetGlyph(
    val vector: ImageVector? = null,
    @DrawableRes val resource: Int = 0
) {
    Palette(resource = R.drawable.ic_palette_art),
    Contrast(resource = R.drawable.ic_sheet_contrast),
    Calendar(Icons.Default.DateRange),
    Person(Icons.Default.Person),
    Account(Icons.Default.AccountBox),
    Lock(Icons.Default.Lock),
    Link(resource = R.drawable.ic_sheet_link),
    Refresh(Icons.Default.Refresh),
    Visible(resource = R.drawable.ic_sheet_visibility),
    Heart(Icons.Default.Favorite),
    Mail(Icons.Default.Email),
    Photo(resource = R.drawable.ic_sheet_photo),
    Notification(Icons.Default.Notifications),
    Download(resource = R.drawable.ic_sheet_download),
    Share(Icons.Default.Share),
    Info(Icons.Default.Info),
    Book(resource = R.drawable.ic_sheet_book),
    Clock(resource = R.drawable.ic_sheet_clock),
    Place(Icons.Default.LocationOn),
    School(resource = R.drawable.ic_sheet_school),
    Edit(Icons.Default.Create),
    Add(Icons.Default.Add),
    Delete(Icons.Default.Delete),
    Approve(Icons.Default.ThumbUp),
    ExpandMore(Icons.Default.KeyboardArrowDown),
    ExpandLess(Icons.Default.KeyboardArrowUp),
    Arrow(Icons.AutoMirrored.Filled.ArrowForward)
}

@Composable
internal fun SheetIcon(glyph: SheetGlyph, tint: Color, size: Dp = 16.dp) {
    val modifier = Modifier.size(size)
    val vector = glyph.vector
    if (vector != null) {
        Icon(vector, contentDescription = null, modifier = modifier, tint = tint)
    } else {
        val color = if (glyph == SheetGlyph.Palette) Color.Unspecified else tint
        Icon(painterResource(glyph.resource), contentDescription = null, modifier = modifier, tint = color)
    }
}
