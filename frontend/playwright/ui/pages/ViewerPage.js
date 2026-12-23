import { BaseWebSocketPage } from "./BaseWebSocketPage";
import { MockWebSocketHelper } from "../../helpers/MockWebSocketHelper";

export class ViewerPage extends BaseWebSocketPage {
  static anyFileId = "c7ce0794-0992-8105-8004-38f280443849";
  static anyPageId = "c7ce0794-0992-8105-8004-38f28044384a";

  async setupLoggedInUser() {
    await this.mockRPC(
      "get-profile",
      "logged-in-user/get-profile-logged-in.json",
    );
  }

  async setupEmptyFile() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-empty-file.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-empty-file.json",
    );
  }

  async setupFileWithSingleBoard() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-single-board.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-single-board.json",
    );
  }

  async setupFileWithMultipleBoards() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-multiple-boards.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-multiple-boards.json",
    );
  }

  async setupFileWithInteractionBlocksChild() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-interaction-blocks-child.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-interaction-blocks-child.json",
    );
  }

  async setupFileWithSmartAnimate() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-smart-animate.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-smart-animate.json",
    );
  }

  async setupFileWithScrollAnimation() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-scroll-animation.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-scroll-animation.json",
    );
  }

  async setupFileWithMotions() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-motion.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-motion.json",
    );
  }

  async setupFileWithRotatedBoardStroke() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-rotated-board-stroke.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-rotated-board-stroke.json",
    );
  }

  async setupFileWithComments() {
    await this.mockRPC(
      /get\-view\-only\-bundle\?/,
      "viewer/get-view-only-bundle-single-board.json",
    );
    await this.mockRPC(
      "get-comment-threads?file-id=*",
      "workspace/get-comment-threads-not-empty.json",
    );
    await this.mockRPC(
      "get-file-fragment?file-id=*&fragment-id=*",
      "viewer/get-file-fragment-single-board.json",
    );
    await this.mockRPC(
      "get-comments?thread-id=*",
      "workspace/get-thread-comments.json",
    );
    await this.mockRPC(
      "update-comment-thread-status",
      "workspace/update-comment-thread-status.json",
    );
  }

  #ws = null;

  constructor(page) {
    super(page);
  }

  async goToViewer({
    fileId = ViewerPage.anyFileId,
    pageId = ViewerPage.anyPageId,
  } = {}) {
    // Same as WorkspacePage.goToWorkspace: skip the reload when already
    // on the target file so repeated setups keep the in-memory file
    // state. Extra query params are ignored.
    const currentParams = new URL(this.page.url()).searchParams;
    const sameFile =
      currentParams.get("screen") === "viewer" &&
      currentParams.get("file-id") === fileId &&
      currentParams.get("page-id") === pageId;
    if (!sameFile) {
      // Same as WorkspacePage.goToWorkspace: drop stale mocks from any
      // previous document before reloading the app.
      MockWebSocketHelper.clear();
      await this.page.goto(
        `/?screen=viewer&file-id=${fileId}&page-id=${pageId}&section=interactions&index=0`,
      );
    }

    this.#ws = await this.waitForNotificationsWebSocket();
    await this.#ws.mockOpen();
  }

  async cleanUp() {
    await this.#ws.mockClose();
  }

  async showComments(clickOptions = {}) {
    await this.page
      .getByRole("button", { name: "Comments (G C)" })
      .click(clickOptions);
  }

  async showCommentsThread(number, clickOptions = {}) {
    await this.page
      .getByTestId(`floating-thread-bubble-${number.toString()}`)
      .click(clickOptions);
  }

  async showCode(clickOptions = {}) {
    await this.page
      .getByRole("button", { name: "Inspect (G I)" })
      .click(clickOptions);
  }
}
