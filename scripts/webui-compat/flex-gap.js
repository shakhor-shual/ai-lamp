(function () {
    const probe = document.createElement("div");
    probe.style.cssText = "position:absolute;visibility:hidden;display:flex;flex-direction:column;row-gap:1px";
    probe.append(document.createElement("div"), document.createElement("div"));
    document.documentElement.appendChild(probe);
    const supportsFlexGap = probe.scrollHeight === 1;
    probe.remove();
    document.documentElement.toggleAttribute("data-ailamp-no-flex-gap", !supportsFlexGap);
})();
