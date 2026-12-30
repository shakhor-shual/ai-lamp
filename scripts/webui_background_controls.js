const cropLabels = {
    en: ["Crop", "Top", "Center", "Bottom"],
    ru: ["Кадрирование", "Сверху", "По центру", "Снизу"],
    de: ["Ausschnitt", "Oben", "Mitte", "Unten"],
    el: ["Περικοπή", "Πάνω", "Κέντρο", "Κάτω"],
    es: ["Encuadre", "Arriba", "Centro", "Abajo"],
    fr: ["Cadrage", "En haut", "Au centre", "En bas"],
    pl: ["Kadrowanie", "Góra", "Środek", "Dół"],
};

export function cropControls(jsx, crop, choose, disabled) {
    const language = document.documentElement.lang.toLowerCase().split("-")[0];
    const [label, ...positions] = cropLabels[language] ?? cropLabels.en;
    return jsx.jsxs("div", {
        className: "ailamp-background-crop",
        role: "group",
        "aria-label": label,
        children: [
            jsx.jsx("span", { className: "text-control-label", children: label }),
            ...["top", "center", "bottom"].map((position, index) => jsx.jsx("button", {
                type: "button",
                title: positions[index],
                "aria-label": positions[index],
                "aria-pressed": position === crop,
                disabled,
                onClick: () => choose(position),
                children: jsx.jsxs("svg", {
                    viewBox: "0 0 24 24", width: 22, height: 22, fill: "none", "aria-hidden": true,
                    children: [
                        jsx.jsx("rect", { x: 4, y: 3, width: 16, height: 18, rx: 2, stroke: "currentColor" }),
                        jsx.jsx("rect", { x: 7, y: 5 + 6 * index, width: 10, height: 3, rx: 1, fill: "currentColor" }),
                    ],
                }),
            }, position)),
        ],
    });
}
