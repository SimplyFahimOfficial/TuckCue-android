package dev.tuckcue.app.ui

import androidx.compose.runtime.Composable
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.Item

// M7 replaces these.

@Composable
fun MediaSection(viewModel: MainViewModel, item: Item, attachments: List<Attachment>) = Unit

@Composable
fun MediaQuickActions(viewModel: MainViewModel) = Unit

@Composable
fun MediaScreen(viewModel: MainViewModel, id: Long) = Unit

@Composable
fun PdfScreen(viewModel: MainViewModel, id: Long) = Unit

@Composable
fun SendMediaScreen(viewModel: MainViewModel, online: OnlineViewModel, id: Long) = Unit

@Composable
fun RecordScreen(viewModel: MainViewModel) = Unit
