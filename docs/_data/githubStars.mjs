// The count is read while building the site, so visitors don't have to contact
// a third party. The page hides it when it is not available, because a failed
// request must not stop the build.
export default async function () {
  try {
    const response = await fetch(
      "https://api.github.com/repos/penpot/penpot",
      { signal: AbortSignal.timeout(10000) },
    );
    if (!response.ok) {
      throw new Error(`HTTP ${response.status}`);
    }
    const { stargazers_count: stars } = await response.json();
    return stars;
  } catch (error) {
    console.warn("Could not read the number of GitHub stars:", error.message);
    return null;
  }
}
