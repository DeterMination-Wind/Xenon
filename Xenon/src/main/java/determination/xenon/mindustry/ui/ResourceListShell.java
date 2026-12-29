/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.mindustry.ui;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXTextField;
import determination.xenon.ui.FXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.List;

import static determination.xenon.util.i18n.I18n.i18n;

/// Reusable fixed pagination, jump-to-page, and back-to-top footer bar shared
/// across Mindustry resource management pages (Mods, Maps, Saves, Schematics).
@NotNullByDefault
public final class ResourceListShell {

    /// Default page size for long resource lists.
    public static final int DEFAULT_PAGE_SIZE = 50;

    private final int pageSize;
    private final Runnable onPageChanged;
    private final Runnable scrollToTopAction;

    private final HBox bar = new HBox(8);
    private final JFXButton prevBtn;
    private final JFXButton nextBtn;
    private final Label pageLabel = new Label();
    private final JFXTextField jumpField = new JFXTextField();
    private final JFXButton jumpBtn;
    private final JFXButton topBtn;

    private int currentPage = 1;
    private int totalItems = 0;

    /// Creates a pagination + back-to-top footer bound to a `ScrollPane`.
    public ResourceListShell(ScrollPane scrollPane, Runnable onPageChanged) {
        this(DEFAULT_PAGE_SIZE, onPageChanged, () -> scrollPane.setVvalue(0));
    }

    /// Creates a pagination + back-to-top footer with custom page size and scroll-top callback.
    public ResourceListShell(int pageSize, Runnable onPageChanged, Runnable scrollToTopAction) {
        this.pageSize = Math.max(1, pageSize);
        this.onPageChanged = onPageChanged;
        this.scrollToTopAction = scrollToTopAction;

        prevBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.pagination.prev"));
        prevBtn.setOnAction(e -> goToPage(currentPage - 1));

        nextBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.pagination.next"));
        nextBtn.setOnAction(e -> goToPage(currentPage + 1));

        jumpField.setPromptText(i18n("xenon.mindustry.pagination.jump_prompt"));
        jumpField.setPrefWidth(64);
        jumpField.setOnAction(e -> jumpFromField());

        jumpBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.pagination.jump"));
        jumpBtn.setOnAction(e -> jumpFromField());

        topBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.pagination.top"));
        topBtn.setOnAction(e -> this.scrollToTopAction.run());

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(8, 0, 0, 0));
        bar.getChildren().setAll(prevBtn, pageLabel, nextBtn, jumpField, jumpBtn, spacer, topBtn);
        updateControls();
    }

    /// Returns the footer bar node to place at the bottom of a resource page.
    public HBox getFooterBar() {
        return bar;
    }

    /// Resets to page 1 and scrolls back to the top (e.g. when clearing search or switching pages).
    public void resetToFirstPage() {
        currentPage = 1;
        scrollToTopAction.run();
        updateControls();
    }

    /// Updates total item count, clamps the active page, and returns the visible slice of `items`.
    public <T> List<T> slice(List<T> items) {
        totalItems = items.size();
        int totalPages = totalPages();
        if (currentPage > totalPages) {
            currentPage = totalPages;
        }
        if (currentPage < 1) {
            currentPage = 1;
        }
        updateControls();
        if (items.isEmpty()) {
            return List.of();
        }
        int from = (currentPage - 1) * pageSize;
        int to = Math.min(items.size(), from + pageSize);
        return items.subList(from, to);
    }

    /// Returns total page count (minimum 1).
    public int totalPages() {
        return Math.max(1, (totalItems + pageSize - 1) / pageSize);
    }

    /// Returns the 1-based current page index.
    public int getCurrentPage() {
        return currentPage;
    }

    /// Navigates to the specified 1-based page if valid and scrolls to top.
    public void goToPage(int page) {
        int clamped = Math.max(1, Math.min(totalPages(), page));
        if (clamped == currentPage) {
            return;
        }
        currentPage = clamped;
        scrollToTopAction.run();
        updateControls();
        onPageChanged.run();
    }

    private void jumpFromField() {
        String raw = jumpField.getText();
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            int target = Integer.parseInt(raw.trim());
            jumpField.clear();
            goToPage(target);
        } catch (NumberFormatException ignored) {
            jumpField.clear();
        }
    }

    private void updateControls() {
        int pages = totalPages();
        pageLabel.setText(i18n("xenon.mindustry.pagination.status", currentPage, pages, totalItems));
        prevBtn.setDisable(currentPage <= 1);
        nextBtn.setDisable(currentPage >= pages);
        boolean multiPage = pages > 1;
        jumpField.setDisable(!multiPage);
        jumpBtn.setDisable(!multiPage);
    }
}
